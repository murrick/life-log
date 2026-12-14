"""R01 against the production DDL, selection, intersection, recovery and revision SQL."""
import json
import re
import sqlite3
import tempfile
from pathlib import Path
from schema_fixture import JAVA, baseline, migrate, upgrade_references, java_strings, statements

delivery = (JAVA / "DeliveryStore.java").read_text()
archive = (JAVA / "EventIndex.java").read_text()
ready = java_strings(re.search(r"String REFERENCES_READY =\s*(.*?);", delivery, re.S)[1])
refs_query = java_strings(re.search(r'rawQuery\(("SELECT id,first_frame,last_frame.*?),\s*new String', delivery, re.S)[1])
seal_query = java_strings(re.search(r'execSQL\(("UPDATE spans SET end_frame=.*?),\s*new Object', archive, re.S)[1])
correction = java_strings(re.search(r'execSQL\(("INSERT INTO outbox\(kind,id,revision.*?),\s*new Object', delivery, re.S)[1])
recovery = statements(archive.split("void recover()", 1)[1].split("void sealSpan", 1)[0])


def sendable(db):
    return db.execute("SELECT kind,id,revision FROM outbox WHERE state='WAITING' AND " + ready
                      + " ORDER BY kind,id,revision").fetchall()


def refs(db, span, start, end):
    return [(key, max(first, start) - first, min(last, end) - max(first, start))
            for key, first, last in db.execute(refs_query, (span, end, start))]


with tempfile.TemporaryDirectory() as work:
    path = Path(work) / "index.sqlite"
    db = sqlite3.connect(path)
    baseline(db)
    migrate(db, references=False)
    obs, old_obs = "0" * 36, "1" * 36
    db.execute("INSERT INTO spans VALUES('live','session',1,1000,100,0,1)")
    db.execute("INSERT INTO spans VALUES('old','session',2,1000,100,0,1)")
    db.execute("INSERT INTO spans VALUES('interrupted','session',3,1000,100,0,1)")
    floor = db.execute("SELECT * FROM sync_floor ORDER BY name").fetchall()
    db.execute("INSERT INTO chunks VALUES('legacy','session','old',1000,0,960,0,NULL,'WRITING')")
    db.execute("UPDATE chunks SET state='COMPLETE',bytes=64,sha256='legacy' WHERE id='legacy'")
    db.execute("INSERT INTO events VALUES('old-event','old',1000,0,1800,'CLOSED')")
    db.execute("INSERT INTO observations VALUES(?,'old',1000,1038,0,1800,'SPEECH')", (old_obs,))
    frozen = '{"schema_version":1,"kind":"CLOSED"}'
    db.execute("UPDATE outbox SET payload=?,state='ACK',receipt='original ACK' WHERE id='old-event'", (frozen,))
    db.execute("UPDATE outbox SET payload='{}' WHERE id=?", (old_obs,))
    db.execute("INSERT INTO manual_audio VALUES('import',1000,32)")
    db.execute("INSERT INTO outbox(kind,id,label,bytes) VALUES('audio','import','MANUAL_IMPORT',32)")
    upgrade_references(db)
    db.commit()
    assert db.execute("SELECT * FROM sync_floor ORDER BY name").fetchall() == floor
    assert db.execute("SELECT * FROM manual_audio").fetchall() == [("import", 1000, 32)]
    assert db.execute("SELECT id,reference_review FROM outbox WHERE reference_review=1 ORDER BY id").fetchall() == [
        (old_obs, 1), ("old-event", 1)]
    assert sendable(db) == [("audio", "import", 0), ("audio", "legacy", 0)]
    db.execute(seal_query, (1800, "old"))
    assert refs(db, "old", 0, 1800) == [("legacy", 0, 960)]
    db.execute(correction, ("old-event", 1))
    db.execute(correction, ("old-event", 1))
    assert db.execute("SELECT revision,payload,state,receipt FROM outbox WHERE id='old-event' ORDER BY revision").fetchall() == [
        (1, frozen, "ACK", "original ACK"), (2, None, "WAITING", None)]
    assert db.execute("SELECT revision,payload FROM outbox WHERE id=?", (old_obs,)).fetchall() == [(0, "{}")]

    # Revisions are created before any file is completed; one chunk arrives later as pre-roll.
    db.execute("INSERT INTO events VALUES('event','live',1000,400,2200,'OPEN')")
    db.execute("UPDATE events SET state='CLOSED',last=2400 WHERE id='event'")
    db.execute("INSERT INTO observations VALUES(?,'live',1000,1050,400,2400,'SPEECH')", (obs,))
    db.execute("INSERT INTO chunks VALUES('later','session','live',1020,960,960,0,NULL,'WRITING')")
    assert all(key not in ("event", obs) for _, key, _ in sendable(db))
    db.execute("UPDATE chunks SET state='COMPLETE',bytes=64,sha256='later',last=2880 WHERE id='later'")
    assert all(key not in ("event", obs) for _, key, _ in sendable(db))
    db.execute("INSERT INTO chunks VALUES('pre','session','live',1000,0,0,0,NULL,'WRITING')")
    db.execute("UPDATE chunks SET state='COMPLETE',bytes=32,sha256='pre',last=960 WHERE id='pre'")
    assert all(key not in ("event", obs) for _, key, _ in sendable(db))
    db.execute(seal_query, (2880, "live"))
    assert {(kind, key, revision) for kind, key, revision in sendable(db) if key in ("event", obs)} == {
        ("event", "event", 1), ("event", "event", 2), ("observation", obs, 0)}
    assert refs(db, "live", 400, 2200) == [("pre", 400, 560), ("later", 0, 1240)]
    expected = refs(db, "live", 400, 2400)
    assert expected == [("pre", 400, 560), ("later", 0, 1440)]
    exact = json.dumps(expected)
    db.execute("UPDATE outbox SET payload=? WHERE id=?", (exact, obs))
    db.execute("UPDATE outbox SET state='PURGED' WHERE id='pre'")
    db.execute("INSERT INTO chunks VALUES('partial','session','interrupted',1000,0,0,0,NULL,'WRITING')")
    db.execute("INSERT INTO events VALUES('interrupted-event','interrupted',1000,0,2400,'OPEN')")
    db.commit()
    db.close()

    db = sqlite3.connect(path)
    for sql in recovery:
        db.execute(sql)
    assert refs(db, "live", 400, 2400) == expected
    assert db.execute("SELECT payload FROM outbox WHERE id=?", (obs,)).fetchone() == (exact,)
    assert db.execute("SELECT state FROM chunks WHERE id='partial'").fetchone() == ("INTERRUPTED",)
    assert refs(db, "interrupted", 0, 2400) == []
    assert ("event", "interrupted-event", 2) in sendable(db)
    db.close()
print("PASS R01: deferred metadata, late pre-roll, immutable retry, event revisions, observation identity, sealed crash recovery and v2 migration")
