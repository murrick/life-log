"""B07-B wire qualification using the accepted Receiver and explicit local Java trust."""
import hashlib
import json
import os
import pathlib
import selectors
import sqlite3
import subprocess
import sys
import uuid
from schema_fixture import JAVA, ROOT

sys.path.insert(0, str(ROOT))
from receiver.test_receiver import PASSWORD, ReceiverChecks  # synthetic local fixtures


def uid():
    return str(uuid.uuid4())


fixture = ReceiverChecks()
try:
    fixture.setUp()
    trust = fixture.work / "fixtures.p12"
    json_jar = os.environ["JSON_JAR"]
    subprocess.run(["keytool", "-importcert", "-noprompt", "-alias", "local-fixture",
                    "-file", str(fixture.cert), "-keystore", str(trust), "-storetype", "PKCS12",
                    "-storepass", "changeit"], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    subprocess.run(["javac", "-cp", json_jar, "-d", str(fixture.work), str(JAVA / "ReceiverClient.java"),
                    str(ROOT / "tests/b07/ClientChecks.java")], check=True)

    def invoke(*args, trusted=True, success=True):
        flags = [f"-Djavax.net.ssl.trustStore={trust}", "-Djavax.net.ssl.trustStorePassword=changeit"] if trusted else []
        run = subprocess.run(["java", *flags, "-cp", str(fixture.work) + os.pathsep + json_jar,
                              "com.goodecho.app.ClientChecks", f"https://localhost:{fixture.port}",
                              fixture.clients["alpha"][1], *args], env={**os.environ, "FIXTURE_PASSWORD": PASSWORD.decode()},
                             capture_output=True, text=True, timeout=30)
        assert (run.returncode == 0) == success, run.stderr
        return run.stdout, run.stderr

    def send(expect, kind, object_id, payload, audio=None, revision=0):
        descriptor = fixture.work / "request.json"
        descriptor.write_text(json.dumps(payload))
        return invoke(expect, kind, object_id, str(revision), str(descriptor), *([str(audio)] if audio else []))[0]

    opus = fixture.work / "tone.opus"
    wav = fixture.work / "external.wav"
    captured = fixture.descriptor(fixture.opus)
    imported = dict(fixture.descriptor(fixture.wav, False), start_utc=None, end_utc=None)
    capture_id, import_id, event_id, observation_id, lost_id, wrong_id = [uid() for _ in range(6)]
    invoke("identity", fixture.clients["alpha"][0])
    _, error = invoke("identity", fixture.clients["alpha"][0], trusted=False, success=False)
    assert "SSLHandshakeException" in error
    metadata = dict(schema_version=1, start_utc=captured["start_utc"], end_utc=None,
                    audio_refs=[{"object_id": capture_id}])
    send("STORED", "event", event_id, dict(metadata, kind="OPEN"), revision=1)
    send("STORED", "observation", observation_id, dict(metadata, kind="SPEECH"))
    first = send("STORED", "audio", capture_id, captured, opus)
    assert first == send("STORED", "audio", capture_id, captured, opus)
    original_hash = hashlib.sha256(wav.read_bytes()).hexdigest()
    send("STORED", "audio", import_id, imported, wav)
    # R01: independently delivered references may be added with a new event revision,
    # whereas the identical observation must retain its originally published payload.
    updated_refs = [{"object_id": capture_id, "start_frame": 400, "frame_count": 560}]
    closed = dict(metadata, kind="CLOSED", end_utc=captured["end_utc"], audio_refs=updated_refs)
    closed_ack = send("STORED", "event", event_id, closed, revision=2)
    assert send("STORED", "event", event_id, closed, revision=2) == closed_ack
    send("STORED", "event", event_id, dict(metadata, kind="OPEN"), revision=1)
    send("METADATA_CONFLICT", "observation", observation_id, dict(metadata, kind="SPEECH", audio_refs=updated_refs))
    send("STORED", "observation", observation_id, dict(metadata, kind="SPEECH"))
    assert hashlib.sha256(wav.read_bytes()).hexdigest() == original_hash

    fixture.halt()
    send("TRANSPORT", "audio", lost_id, captured, opus)
    wrapper = """
import os
from receiver.server import Handler, main
reply = Handler.reply
def seen(self, code, body):
    if code == 201 and body.get('object_id') == os.environ['DROP_ACK']:
        self.close_connection = True
        return
    if code == 201 and body.get('object_id') == os.environ['WRONG_ACK']:
        body = dict(body, sha256='0'*64)
    reply(self, code, body)
Handler.reply = seen
raise SystemExit(main())
"""
    fixture.proc = subprocess.Popen([sys.executable, "-c", wrapper, "--root", str(fixture.root), "serve",
                                     "--port", "0", "--cert", str(fixture.cert), "--key", str(fixture.key)],
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                                    env={**os.environ, "DROP_ACK": lost_id, "WRONG_ACK": wrong_id})
    with selectors.DefaultSelector() as selector:
        selector.register(fixture.proc.stdout, selectors.EVENT_READ)
        assert selector.select(10)
    fixture.port = int(fixture.proc.stdout.readline().rsplit(":", 1)[1])
    send("TRANSPORT", "audio", lost_id, captured, opus)
    send("STORED", "audio", lost_id, captured, opus)
    send("INVALID_ACK", "audio", wrong_id, captured, opus)
    assert opus.is_file()
    with sqlite3.connect(fixture.root / "receiver.sqlite3") as db:
        assert db.execute("SELECT COUNT(*) FROM objects WHERE object_id=?", (lost_id,)).fetchone() == (1,)
        descriptor, = db.execute("SELECT descriptor FROM objects WHERE object_id=?", (import_id,)).fetchone()
        assert json.loads(descriptor) == imported
        assert db.execute("SELECT COUNT(*) FROM metadata").fetchone() == (3,)
    print("PASS: verified TLS, identity, CAPTURE and MANUAL_IMPORT bytes, metadata before audio, stable ACK, lost and invalid ACK, event revision and observation immutability")
finally:
    fixture.doCleanups()
