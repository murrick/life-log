"""Local integration tests with real TLS, SQLite and synthetic audio."""
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import selectors
import socket
import sqlite3
import ssl
import subprocess
import sys
import tempfile
import time
import unittest
import uuid

from .store import Store

START = "2026-12-14T09:00:00Z"
END = "2026-12-14T09:00:01Z"
BOUNDARY = "b07-a-fixture"
PASSWORD = b"synthetic-only-password"
WORK_QUOTA = 256 * 1024


def uid():
    return str(uuid.uuid4())


class ReceiverChecks(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.work = Path(self.temp.name)
        self.root = self.work / "private"
        self.cert, self.key = self.work / "cert.pem", self.work / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                        "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost",
                        "-keyout", str(self.key), "-out", str(self.cert)], check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.tls = ssl.create_default_context(cafile=str(self.cert))
        self.clients = {}
        store = Store(self.root)
        try:
            for name in ("alpha", "beta", "disabled"):
                self.clients[name] = (store.create_user(name, name.title(), PASSWORD, WORK_QUOTA),
                                      store.add_device(name, uid()))
            self.extra = store.add_device("alpha", uid())
            store.set_status("disabled", "DISABLED")
        finally:
            store.close()
        for name in ("tone.opus", "external.wav"):
            subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=1",
                            str(self.work / name)], check=True)
        self.opus = (self.work / "tone.opus").read_bytes()
        self.wav = (self.work / "external.wav").read_bytes()
        self.proc = None
        self.addCleanup(self.halt)
        self.start()

    def start(self):
        self.proc = subprocess.Popen([sys.executable, "-m", "receiver.server", "--root", str(self.root),
                                      "serve", "--port", "0", "--cert", str(self.cert), "--key", str(self.key),
                                      "--deadline", "20", "--import-limit-mib", "1"],
                                     stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        with selectors.DefaultSelector() as sel:
            sel.register(self.proc.stdout, selectors.EVENT_READ)
            if not sel.select(10):
                self.fail("Receiver startup timeout")
        line = self.proc.stdout.readline()
        self.assertTrue(line.startswith("Listening on "), line)
        self.port = int(line.rsplit(":", 1)[1])

    def halt(self):
        if self.proc is None:
            return ""
        self.proc.kill()
        _, errors = self.proc.communicate(timeout=10)
        self.proc = None
        return errors

    def headers(self, client, device=None, password=PASSWORD):
        if client is None:
            return {}
        return {"Authorization": "Basic " + base64.b64encode(client.encode() + b":" + password).decode(),
                "X-Device-ID": device or self.clients[client][1]}

    def call(self, method, path, client="alpha", body=None, headers=None):
        connection = http.client.HTTPSConnection("localhost", self.port, context=self.tls, timeout=8)
        try:
            connection.request(method, "/api/v1/" + path, body=body,
                               headers={**self.headers(client), **(headers or {})})
            response = connection.getresponse()
            return response.status, json.loads(response.read())
        finally:
            connection.close()

    def descriptor(self, data, capture=True):
        result = dict(schema_version=1, source="CAPTURE" if capture else "MANUAL_IMPORT",
                      format="ogg-opus" if capture else "wav",
                      media_type="audio/ogg" if capture else "audio/wav",
                      size_bytes=len(data), sha256=hashlib.sha256(data).hexdigest(),
                      start_utc=START, end_utc=END)
        if capture:
            result.update(session_id=uid(), span_id=uid(), start_frame=0, frame_count=48000, sample_rate_hz=48000)
        return result

    @staticmethod
    def multipart(descriptor, data):
        prefix = (f"--{BOUNDARY}\r\nContent-Disposition: form-data; name=\"descriptor\"\r\n"
                  "Content-Type: application/json\r\n\r\n").encode()
        prefix += json.dumps(descriptor, indent=2).encode()
        prefix += (f"\r\n--{BOUNDARY}\r\nContent-Disposition: form-data; name=\"file\"; "
                   "filename=\"ignored.wav\"\r\nContent-Type: application/octet-stream\r\n\r\n").encode()
        return prefix, data, f"\r\n--{BOUNDARY}--\r\n".encode()

    def upload(self, key, descriptor, data, client="alpha"):
        return self.call("PUT", "objects/" + key, client, b"".join(self.multipart(descriptor, data)),
                         {"Content-Type": f"multipart/form-data; boundary={BOUNDARY}"})

    def socket_upload(self, key, descriptor, data, full):
        prefix, binary, suffix = self.multipart(descriptor, data)
        headers = self.headers("alpha")
        headers.update({"Host": "localhost", "Content-Type": f"multipart/form-data; boundary={BOUNDARY}",
                        "Content-Length": str(len(prefix) + len(binary) + len(suffix))})
        request = f"PUT /api/v1/objects/{key} HTTP/1.1\r\n"
        request += "".join(f"{key}: {value}\r\n" for key, value in headers.items()) + "\r\n"
        conn = self.tls.wrap_socket(socket.create_connection(("127.0.0.1", self.port), timeout=5),
                                    server_hostname="localhost")
        conn.sendall(request.encode() + prefix)
        conn.sendall(binary + suffix if full else binary[:len(binary) // 2])
        return conn

    def eventually(self, condition):
        until = time.monotonic() + 8
        while time.monotonic() < until:
            if condition():
                return
            time.sleep(.05)
        self.fail("Asynchronous operation did not complete")

    def test_auth_disabled_and_rate_limit(self):
        self.assertEqual(self.call("GET", "health", None), (200, {"status": "OK"}))
        self.assertEqual(self.call("GET", "me", None)[0], 401)
        self.assertEqual(self.call("GET", "me", "disabled"), (403, {"error": "USER_DISABLED"}))
        self.assertEqual(self.call("GET", "me", headers={"X-Device-ID": self.clients["beta"][1]})[0], 403)
        status, user = self.call("GET", "me", headers={"X-Device-ID": self.extra})
        self.assertEqual((status, user["user_id"], user["device_id"]), (200, self.clients["alpha"][0], self.extra))
        self.assertNotIn("digest", user)
        for _ in range(5):
            self.assertEqual(self.call("GET", "me", headers=self.headers("alpha", password=b"bad"))[0], 401)
        self.assertEqual(self.call("GET", "me")[0], 429)
        with sqlite3.connect(self.root / "receiver.sqlite3") as db:
            salts = db.execute("SELECT salt,digest FROM users").fetchall()
        self.assertEqual(len(set(salts)), 3)
        errors = self.halt()
        self.assertNotIn(PASSWORD.decode(), errors)
        self.assertNotIn("Authorization", errors)

    def test_storage_retry_integrity_and_isolation(self):
        key, descriptor = uid(), self.descriptor(self.opus)
        code, first = self.upload(key, descriptor, self.opus)
        self.assertEqual(code, 201)
        self.assertEqual(first["sha256"], descriptor["sha256"])
        self.assertEqual(first["size_bytes"], len(self.opus))
        self.assertEqual(self.upload(key, descriptor, self.opus), (200, first))
        altered = bytes([self.opus[0] ^ 1]) + self.opus[1:]
        self.assertEqual(self.upload(key, descriptor, altered), (409, {"error": "OBJECT_CONFLICT"}))
        self.assertEqual(self.upload(key, dict(descriptor, format="opus"), self.opus)[0], 409)
        self.assertEqual(self.upload(uid(), dict(descriptor, size_bytes=len(self.opus) + 1), self.opus),
                         (422, {"error": "SIZE_MISMATCH"}))
        self.assertEqual(self.upload(uid(), dict(descriptor, sha256="0" * 64), self.opus),
                         (422, {"error": "HASH_MISMATCH"}))
        self.assertEqual(self.call("GET", "objects/" + key + "/status", "beta")[0], 404)
        self.assertEqual(self.call("GET", "usage", "beta")[1]["stored_bytes"], 0)
        self.assertEqual(self.upload(key, self.descriptor(self.wav, False), self.wav, "beta")[0], 201)
        self.assertEqual(self.call("GET", "usage", "beta")[1]["stored_bytes"], len(self.wav))
        actual = {hashlib.sha256(file.read_bytes()).hexdigest() for file in (self.root / "objects").glob("*.audio")}
        self.assertEqual(actual, {descriptor["sha256"], hashlib.sha256(self.wav).hexdigest()})
        self.assertEqual(self.call("GET", "usage")[1]["reserved_bytes"], 0)

    def test_durable_ack_rejects_same_size_corruption(self):
        key, descriptor = uid(), self.descriptor(self.opus)
        code, first = self.upload(key, descriptor, self.opus)
        self.assertEqual(code, 201)
        status_path = f"objects/{key}/status"
        self.assertEqual(self.call("GET", status_path), (200, first))

        file, = (self.root / "objects").glob("*.audio")
        altered = bytes([self.opus[0] ^ 1]) + self.opus[1:]
        file.write_bytes(altered)
        self.assertEqual(file.stat().st_size, first["size_bytes"])

        error = (503, {"error": "STORED_FILE_UNAVAILABLE"})
        self.assertEqual(self.call("GET", status_path), error)
        self.assertEqual(self.upload(key, descriptor, self.opus), error)
        self.assertEqual(file.read_bytes(), altered)
        self.assertEqual(self.call("GET", "usage")[1]["stored_bytes"], len(altered))

    def test_manual_import_accepts_unknown_recording_times(self):
        base = self.descriptor(self.wav, capture=False)
        for start, end, client in ((None, None, "alpha"), (START, None, "alpha"), (None, END, "beta")):
            with self.subTest(start=start, end=end):
                key = uid()
                descriptor = dict(base, start_utc=start, end_utc=end)
                code, first = self.upload(key, descriptor, self.wav, client)
                self.assertEqual(code, 201)
                self.assertEqual(self.upload(key, descriptor, self.wav, client), (200, first))
                with sqlite3.connect(self.root / "receiver.sqlite3") as db:
                    stored, = db.execute("SELECT descriptor FROM objects WHERE object_id=?", (key,)).fetchone()
                self.assertEqual(json.loads(stored), descriptor)

        invalid = (400, {"error": "INVALID_DESCRIPTOR"})
        self.assertEqual(self.upload(uid(), dict(base, start_utc=END, end_utc=START), self.wav), invalid)
        self.assertEqual(self.upload(uid(), dict(base, start_utc=None, end_utc="unknown"), self.wav), invalid)
        capture = self.descriptor(self.opus)
        for field in ("start_utc", "end_utc"):
            self.assertEqual(self.upload(uid(), {**capture, field: None}, self.opus), invalid)

    def test_lost_ack_restart_and_concurrent_quota(self):
        key, descriptor = uid(), self.descriptor(self.opus)
        with self.socket_upload(key, descriptor, self.opus, full=True):
            pass
        self.eventually(lambda: self.call("GET", f"objects/{key}/status")[0] == 200)
        self.assertEqual(self.upload(key, descriptor, self.opus)[0], 200)

        # An authorized import reserves almost all remaining quota while an existing WAV cannot fit.
        interrupted = uid()
        data = bytes(WORK_QUOTA - len(self.opus) - 100)
        large = self.descriptor(data, False)
        partial = self.socket_upload(interrupted, large, data, full=False)
        self.addCleanup(partial.close)
        self.eventually(lambda: self.call("GET", "usage")[1]["reserved_bytes"] == len(data))
        self.assertEqual(self.upload(uid(), self.descriptor(self.wav, False), self.wav),
                         (507, {"error": "QUOTA_EXCEEDED"}))
        self.assertEqual(self.upload(uid(), self.descriptor(self.wav, False), self.wav, "beta")[0], 201)
        self.assertEqual(self.call("GET", f"objects/{interrupted}/status")[0], 404)
        self.assertEqual(self.upload(interrupted, large, data), (409, {"error": "UPLOAD_IN_PROGRESS"}))
        self.halt()
        partial.close()
        self.start()
        self.assertEqual(self.call("GET", f"objects/{interrupted}/status")[0], 404)
        self.assertEqual(self.call("GET", "usage")[1]["reserved_bytes"], 0)
        self.assertEqual(list((self.root / "objects").glob("*.part")), [])
        self.assertEqual(self.call("GET", f"objects/{key}/status")[0], 200)
        self.assertEqual(self.upload(interrupted, self.descriptor(self.wav, False), self.wav)[0], 201)

    def test_metadatas_arrive_independently(self):
        audio, event, observation = uid(), uid(), uid()
        ref = {"object_id": audio, "start_frame": 0, "frame_count": 48000}
        body = {"schema_version": 1, "kind": "CLOSED", "start_utc": START, "end_utc": END, "audio_refs": [ref]}
        headers = {"Content-Type": "application/json"}
        put = lambda path, value, user="alpha": self.call("PUT", path, user, json.dumps(value).encode(), headers)
        path = f"events/{event}/revisions/"
        self.assertEqual(put(path + "2", body)[0], 201)
        self.assertEqual(put(path + "1", dict(body, kind="OPEN", end_utc=None))[0], 201)
        self.assertEqual(put(path + "2", body)[0], 200)
        self.assertEqual(put(path + "2", dict(body, kind="OPEN"))[0], 409)
        self.assertEqual(put(path + "2", dict(body, kind="OPEN"), "beta")[0], 201)
        self.assertEqual(put(path + "3", dict(body, user_id=self.clients["beta"][0]))[0], 400)
        observed = dict(body, kind="NON_SPEECH", audio_refs=[])
        self.assertEqual(put("observations/" + observation, observed)[0], 201)
        self.assertEqual(put("observations/" + observation, observed)[0], 200)
        self.assertEqual(self.call("GET", f"objects/{audio}/status")[0], 404)
        self.assertEqual(self.upload(audio, self.descriptor(self.opus), self.opus)[0], 201)
        self.halt()
        with sqlite3.connect(self.root / "receiver.sqlite3") as db:
            value = db.execute("SELECT descriptor FROM metadata WHERE user_id=? AND id=? AND revision=2",
                               (self.clients["alpha"][0], event)).fetchone()[0]
            self.assertEqual(json.loads(value)["audio_refs"], [ref])

    def test_restart_after_rename_before_index_commit(self):
        self.halt()
        key, descriptor = uid(), self.descriptor(self.opus)
        store = Store(self.root)
        try:
            user = dict(user_id=self.clients["alpha"][0], quota_bytes=WORK_QUOTA)
            _, token = store.reserve(user, self.clients["alpha"][1], key, descriptor)
            store.object_path(token).write_bytes(self.opus)
        finally:
            store.close()
        self.start()
        self.assertEqual(self.call("GET", f"objects/{key}/status")[0], 404)
        self.assertEqual(self.call("GET", "usage")[1]["reserved_bytes"], 0)
        self.assertFalse((self.root / "objects" / (token + ".audio")).exists())
        self.assertEqual(self.upload(key, descriptor, self.opus)[0], 201)


if __name__ == "__main__":
    unittest.main()
