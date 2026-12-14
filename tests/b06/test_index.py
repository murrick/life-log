"""Run production schema, recovery and timeline SQL on a file-backed SQLite fixture."""
import ast
import pathlib
import re
import sqlite3
import tempfile
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "b07"))
from schema_fixture import migrate

source = pathlib.Path("SaidIt/src/main/java/com/goodecho/app/EventIndex.java").read_text()


def strings(expression):
    return "".join(ast.literal_eval(s) for s in re.findall(r'"(?:[^"\\]|\\.)*"', expression))


with tempfile.TemporaryDirectory() as work:
    path = pathlib.Path(work) / "index.sqlite"
    db = sqlite3.connect(path)
    schema = source.split("void onCreate", 1)[1].split("void onUpgrade", 1)[0]
    for statement in re.findall(r"db.execSQL\((.*?)\);", schema, re.S):
        db.execute(strings(statement))
    db.execute("INSERT INTO sessions VALUES ('session',1000,100,NULL,'ACTIVE')")
    db.execute("INSERT INTO spans VALUES ('span','session',1,1000,100,2880960,1)")
    db.execute("INSERT INTO gaps VALUES ('gap','session',70000,NULL,'TEST','PENDING')")
    db.executemany("INSERT INTO chunks VALUES (?,?,?,?,?,?,?,?,?)", [
        ("a", "session", "span", 1000, 0, 2880000, 100, "hash", "COMPLETE"),
        ("b", "session", "span", 61000, 2880000, 2880960, 100, "hash", "COMPLETE"),
        ("c", "session", "span", 61020, 2880960, 2881920, 100, None, "WRITING"),
    ])
    db.execute("INSERT INTO events VALUES ('event','span',1030,1440,2880960,'PROVISIONAL_END')")
    db.execute("INSERT INTO boundaries VALUES ('rev','event','PROVISIONAL_END',2880960,NULL,3000000,3001000)")
    migrate(db)
    db.commit()
    db.close()

    db = sqlite3.connect(path)
    recovery = source.split("void recover()", 1)[1].split("void closeObservation", 1)[0]
    for statement in re.findall(r"db.execSQL\((.*?)\);", recovery, re.S):
        db.execute(strings(statement))
    assert db.execute("SELECT state FROM chunks WHERE id='c'").fetchone() == ("INTERRUPTED",)
    assert db.execute("SELECT state FROM events WHERE id='event'").fetchone() == ("INCOMPLETE",)
    assert db.execute("SELECT result,end_utc FROM gaps").fetchone() == ("INTERRUPTED", None)
    assert db.execute("SELECT state,end_utc FROM sessions").fetchone() == ("INTERRUPTED", None)
    assert db.execute("SELECT kind FROM boundaries").fetchone() == ("PROVISIONAL_END",)
    timeline = strings(re.search(r"String sql = (.*?);", source, re.S)[1])
    rows = {r[0]: r for r in db.execute(timeline, ("0",))}
    assert rows["event"][5] == 61020 and rows["c"][2] == "INTERRUPTED"
    assert any(r[1:3] == ("OBSERVATION", "UNKNOWN") for r in rows.values())
    audio = strings(re.search(r'rawQuery\(("SELECT COALESCE.*?") \+ where,', source, re.S)[1])
    assert db.execute(audio, ("2880960", "1440", "span", "2880960", "1440")).fetchone() == (2879520,)
    try:
        db.execute("INSERT INTO chunks VALUES ('dup','session','span',1000,0,960,1,'hash','COMPLETE')")
    except sqlite3.IntegrityError:
        pass
    else:
        raise AssertionError("Duplicate chunk offset accepted")
    print("PASS: SQLite restart recovery, immutable revision, timeline, multi-chunk intersection and duplicate protection")
