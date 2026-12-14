"""Atomic activation, capture/event/observation snapshots and restart against file-backed SQLite."""
import pathlib
import sqlite3
import tempfile
import uuid
from schema_fixture import JAVA, baseline, migrate, statements, java_strings
import re


def identifier():
    return str(uuid.uuid4())


with tempfile.TemporaryDirectory() as tmp:
    path = pathlib.Path(tmp) / "index.sqlite"
    db = sqlite3.connect(path)
    baseline(db)
    legacy, fresh, event, observation, gap = [identifier() for _ in range(5)]
    db.execute("INSERT INTO chunks VALUES(?,'legacy','oldspan',1000,0,960,0,NULL,'WRITING')", (legacy,))
    db.execute("INSERT INTO sessions VALUES('legacy',1000,100,NULL,'ACTIVE')")
    db.execute("INSERT INTO events VALUES('old-event','oldspan',1000,0,960,'OPEN')")
    migrate(db)
    db.execute("UPDATE chunks SET state='COMPLETE',bytes=64,sha256='legacy' WHERE id=?", (legacy,))
    db.execute("UPDATE events SET state='CLOSED' WHERE id='old-event'")
    assert db.execute("SELECT COUNT(*) FROM outbox").fetchone()[0] == 0
    db.execute("INSERT INTO sessions VALUES('new',2000,200,NULL,'ACTIVE')")
    db.execute("INSERT INTO chunks VALUES(?,'new','span',2000,0,0,0,NULL,'WRITING')", (fresh,))
    db.execute("INSERT INTO events VALUES(?,'span',2000,0,960,'OPEN')", (event,))
    db.execute("UPDATE events SET last=1920 WHERE id=?", (event,))
    db.execute("UPDATE events SET last=2880,state='CLOSED' WHERE id=?", (event,))
    assert db.execute("SELECT revision,label,end_ms FROM outbox WHERE kind='event' ORDER BY revision").fetchall() == [
        (1, "OPEN", None), (2, "CLOSED", 2060)]
    db.commit()

    db.execute("UPDATE chunks SET state='COMPLETE',bytes=64,sha256='qualified',last=2880 WHERE id=?", (fresh,))
    db.rollback()
    assert db.execute("SELECT id FROM outbox WHERE kind='audio'").fetchall() == []
    db.execute("UPDATE chunks SET state='COMPLETE',bytes=64,sha256='qualified',last=2880 WHERE id=?", (fresh,))
    db.execute("INSERT INTO observations VALUES(?,'span',2000,NULL,0,0,'SPEECH')", (observation,))
    db.execute("UPDATE observations SET end_utc=2020,last=960 WHERE id=?", (observation,))
    assert not db.execute("SELECT id FROM outbox WHERE id=?", (observation,)).fetchall()
    db.execute("INSERT INTO gaps VALUES(?,'new',2100,NULL,'TEST','PENDING')", (gap,))
    db.commit()
    db.close()

    db = sqlite3.connect(path)
    recovery = (JAVA / "EventIndex.java").read_text().split("void recover()", 1)[1].split("void closeObservation", 1)[0]
    for sql in statements(recovery):
        db.execute(sql)
    schema = (JAVA / "OutboxSchema.java").read_text().split("static void closingObservation", 1)[1]
    sql = java_strings(re.search(r"db.execSQL\((.*), new Object", schema, re.S)[1])
    db.execute(sql, (None, None))
    db.commit()
    assert db.execute("SELECT label,bytes,hash FROM outbox WHERE id=?", (fresh,)).fetchall() == [
        ("CAPTURE", 64, "qualified")]
    assert db.execute("SELECT end_ms,last_frame FROM outbox WHERE id=?", (observation,)).fetchall() == [(2020, 960)]
    assert db.execute("SELECT label,end_ms FROM outbox WHERE id=?", (gap,)).fetchall() == [("CAPTURE_GAP", None)]
    unknown, = db.execute("SELECT id FROM outbox WHERE label='UNKNOWN'").fetchone()
    assert str(uuid.UUID(unknown)) == unknown
    assert not db.execute("SELECT id FROM outbox WHERE id=? OR id='old-event'", (legacy,)).fetchall()
    db.close()
print("PASS: activation excludes legacy rows, atomic publication and rollback, revision snapshots, observation and gap recovery")

# Use the production purge SQL to test the two file-system crash windows and RETAIN.
with tempfile.TemporaryDirectory() as tmp:
    path = pathlib.Path(tmp) / "purge.sqlite"
    db = sqlite3.connect(path)
    baseline(db)
    migrate(db)
    target = identifier()
    db.execute("INSERT INTO chunks VALUES(?,'s','span',2000,0,960,0,NULL,'WRITING')", (target,))
    db.execute("UPDATE chunks SET state='COMPLETE',bytes=64,sha256='qualified' WHERE id=?", (target,))
    audio = pathlib.Path(tmp) / (target + ".opus")
    audio.write_bytes(bytes(64))
    source = (JAVA / "DeliveryStore.java").read_text().split("void purge", 1)[1].split("String summary", 1)[0]
    selection = java_strings(re.search(r'db.rawQuery\((.*?)\+ criteria', source, re.S)[1])
    suffix = " AND receipt IS NOT NULL ORDER BY rowid LIMIT 64"
    for policy in ("state IN ('ACK','PURGING')", "state='PURGING'"):
        assert not db.execute(selection + policy + suffix).fetchall()
    db.execute("UPDATE outbox SET state='ACK',receipt='verified fixture' WHERE id=?", (target,))
    assert not db.execute(selection + "state='PURGING'" + suffix).fetchall() and audio.is_file()
    transitions = [java_strings(m) for m in re.findall(r'db.execSQL\((.*?), new Object\[\]\{id\}', source)]
    with db:
        for transition in transitions[:2]:
            db.execute(transition, (target,))
    db.close()
    assert audio.is_file()
    db = sqlite3.connect(path)
    assert db.execute(selection + "state='PURGING'" + suffix).fetchone() == (target, "CAPTURE", "PURGING")
    assert db.execute("SELECT state FROM chunks WHERE id=?", (target,)).fetchone() == ("PURGED",)
    audio.unlink()
    db.close()
    db = sqlite3.connect(path)
    audio.unlink(missing_ok=True)
    db.execute(transitions[2], (target,))
    assert db.execute("SELECT state,receipt FROM outbox").fetchone() == ("PURGED", "verified fixture")
    assert not db.execute(selection + "state='PURGING'" + suffix).fetchall()
    db.close()
print("PASS: RETAIN retains, unacknowledged files excluded, restart before/after unlink preserves receipt")
