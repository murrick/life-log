"""Single-process receiver store. SQLite transactions serialize quota reservations."""
import contextlib
import datetime as dt
import fcntl
import hashlib
import hmac
import json
import os
from pathlib import Path
import sqlite3
import uuid

GIB = 1024**3
PASSWORD_OPTIONS = dict(n=32768, r=8, p=1, maxmem=64 * 1024**2, dklen=32)
RECORD_LIMIT = 100_000


class Error(Exception):
    def __init__(self, status, code):
        super().__init__(code)
        self.status, self.code = status, code


def now():
    return dt.datetime.now(dt.timezone.utc).isoformat(timespec="microseconds").replace("+00:00", "Z")


def canonical(value):
    return json.dumps(value, ensure_ascii=True, sort_keys=True, separators=(",", ":"), allow_nan=False)


def password_hash(password, salt):
    return hashlib.scrypt(password, salt=salt, **PASSWORD_OPTIONS)


def sync_dir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


SCHEMA = """
CREATE TABLE IF NOT EXISTS users (
  user_id TEXT PRIMARY KEY, login TEXT UNIQUE NOT NULL, display_name TEXT NOT NULL,
  status TEXT NOT NULL CHECK(status IN ('ACTIVE','DISABLED')),
  created_at TEXT NOT NULL, quota_bytes INTEGER NOT NULL, salt BLOB NOT NULL, digest BLOB NOT NULL
);
CREATE TABLE IF NOT EXISTS devices (
  device_id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(user_id), created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS objects (
  user_id TEXT NOT NULL REFERENCES users(user_id), object_id TEXT NOT NULL,
  token TEXT NOT NULL UNIQUE, size_bytes INTEGER NOT NULL, sha256 TEXT NOT NULL,
  descriptor TEXT NOT NULL, device_id TEXT NOT NULL REFERENCES devices(device_id),
  status TEXT NOT NULL CHECK(status IN ('RECEIVING','STORED')), stored_at TEXT,
  PRIMARY KEY(user_id, object_id)
);
CREATE TABLE IF NOT EXISTS metadata (
  user_id TEXT NOT NULL REFERENCES users(user_id), kind TEXT NOT NULL, id TEXT NOT NULL,
  revision INTEGER NOT NULL, descriptor TEXT NOT NULL, device_id TEXT NOT NULL REFERENCES devices(device_id),
  stored_at TEXT NOT NULL, PRIMARY KEY(user_id, kind, id, revision)
);
"""


class Store:
    def __init__(self, root):
        self.root = Path(root)
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        if self.root.stat().st_mode & 0o077:
            raise RuntimeError("Store directory must be private (mode 0700)")
        self.files = self.root / "objects"
        self.files.mkdir(mode=0o700, exist_ok=True)
        self.lock = (self.root / ".receiver.lock").open("a+b")
        try:
            fcntl.flock(self.lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with self.connect() as db:
                db.executescript(SCHEMA)
            sync_dir(self.root)
            sync_dir(self.root.parent)
            self.recover()
        except BaseException:
            self.lock.close()
            raise

    def close(self):
        self.lock.close()

    @contextlib.contextmanager
    def connect(self, write=False):
        db = sqlite3.connect(self.root / "receiver.sqlite3", timeout=5)
        db.row_factory = sqlite3.Row
        try:
            db.execute("PRAGMA foreign_keys=ON")
            db.execute("PRAGMA synchronous=FULL")
            if write:
                db.execute("BEGIN IMMEDIATE")
            with db:
                yield db
        finally:
            db.close()

    def create_user(self, login, name, password, quota):
        user = str(uuid.uuid4())
        salt = os.urandom(16)
        with self.connect(True) as db:
            db.execute("INSERT INTO users VALUES (?,?,?,?,?,?,?,?)",
                       (user, login, name, "ACTIVE", now(), quota, salt, password_hash(password, salt)))
        return user

    def add_device(self, login, device):
        with self.connect(True) as db:
            user = db.execute("SELECT user_id FROM users WHERE login=?", (login,)).fetchone()
            if user is None:
                raise Error(404, "USER_NOT_FOUND")
            db.execute("INSERT INTO devices VALUES (?,?,?)", (device, user["user_id"], now()))
        return device

    def set_status(self, login, status):
        with self.connect(True) as db:
            if not db.execute("UPDATE users SET status=? WHERE login=?", (status, login)).rowcount:
                raise Error(404, "USER_NOT_FOUND")

    def authenticate(self, login, password, device):
        with self.connect() as db:
            row = db.execute("SELECT * FROM users WHERE login=?", (login,)).fetchone()
            salt = row["salt"] if row else bytes(16)
            digest = row["digest"] if row else bytes(32)
            linked = db.execute("SELECT user_id FROM devices WHERE device_id=?", (device,)).fetchone()
        valid = hmac.compare_digest(password_hash(password, salt), digest)
        if not valid or row is None:
            raise Error(401, "INVALID_CREDENTIALS")
        if row["status"] != "ACTIVE":
            raise Error(403, "USER_DISABLED")
        if linked is None or linked["user_id"] != row["user_id"]:
            raise Error(403, "DEVICE_NOT_ALLOWED")
        return {key: row[key] for key in ("user_id", "login", "display_name", "status", "created_at", "quota_bytes")}

    def object_path(self, token, suffix="audio"):
        return self.files / (token + "." + suffix)

    def usage(self, user):
        with self.connect() as db:
            return self._usage(db, user)

    @staticmethod
    def _usage(db, user):
        result = dict(stored_bytes=0, reserved_bytes=0)
        for row in db.execute("SELECT status, SUM(size_bytes) AS bytes FROM objects WHERE user_id=? GROUP BY status",
                              (user,)):
            result["stored_bytes" if row["status"] == "STORED" else "reserved_bytes"] = row["bytes"]
        return result

    @staticmethod
    def _check_rows(db, user, table):
        count = db.execute(f"SELECT COUNT(*) FROM {table} WHERE user_id=?", (user,)).fetchone()[0]
        if count >= RECORD_LIMIT:
            raise Error(507, "RECORD_LIMIT")

    def reserve(self, user, device, object_id, descriptor):
        uid = user["user_id"]
        with self.connect(True) as db:
            row = db.execute("SELECT * FROM objects WHERE user_id=? AND object_id=?", (uid, object_id)).fetchone()
            if row:
                if row["descriptor"] != canonical(descriptor):
                    raise Error(409, "OBJECT_CONFLICT")
                if row["status"] != "STORED":
                    raise Error(409, "UPLOAD_IN_PROGRESS")
                return row, None
            self._check_rows(db, uid, "objects")
            if sum(self._usage(db, uid).values()) + descriptor["size_bytes"] > user["quota_bytes"]:
                raise Error(507, "QUOTA_EXCEEDED")
            token = uuid.uuid4().hex
            db.execute("INSERT INTO objects VALUES (?,?,?,?,?,?,?,?,NULL)",
                       (uid, object_id, token, descriptor["size_bytes"], descriptor["sha256"],
                        canonical(descriptor), device, "RECEIVING"))
        return None, token

    def commit_audio(self, token):
        os.rename(self.object_path(token, "part"), self.object_path(token))
        sync_dir(self.files)
        with self.connect(True) as db:
            db.execute("UPDATE objects SET status='STORED',stored_at=? WHERE token=? AND status='RECEIVING'",
                       (now(), token))
            row = db.execute("SELECT * FROM objects WHERE token=?", (token,)).fetchone()
        return row

    def discard(self, token):
        # Also safe if an error occurred after the commit. Completed material is never removed.
        with self.connect(True) as db:
            row = db.execute("SELECT status FROM objects WHERE token=?", (token,)).fetchone()
            if row is None or row["status"] != "RECEIVING":
                return
            self.object_path(token, "part").unlink(missing_ok=True)
            self.object_path(token).unlink(missing_ok=True)
            sync_dir(self.files)
            db.execute("DELETE FROM objects WHERE token=?", (token,))

    def recover(self):
        with self.connect() as db:
            rows = db.execute("SELECT token FROM objects WHERE status='RECEIVING'").fetchall()
        for row in rows:
            self.discard(row["token"])

    def check_file(self, row):
        try:
            path = self.object_path(row["token"])
            digest = hashlib.sha256()
            with path.open("rb") as file:
                remaining = row["size_bytes"]
                while remaining:
                    block = file.read(min(remaining, 64 * 1024))
                    if not block:
                        break
                    digest.update(block)
                    remaining -= len(block)
                if remaining == 0 and not file.read(1) and digest.hexdigest() == row["sha256"]:
                    return
        except OSError:
            pass
        raise Error(503, "STORED_FILE_UNAVAILABLE")

    def status(self, user, object_id):
        with self.connect() as db:
            row = db.execute("SELECT * FROM objects WHERE user_id=? AND object_id=? AND status='STORED'",
                             (user, object_id)).fetchone()
        if row is None:
            raise Error(404, "OBJECT_NOT_FOUND")
        self.check_file(row)
        return row

    @staticmethod
    def ack(row):
        return {key: row[key] for key in ("object_id", "status", "sha256", "size_bytes", "stored_at")}

    def put_metadata(self, user, device, kind, key, revision, value):
        body = canonical(value)
        with self.connect(True) as db:
            row = db.execute("SELECT descriptor,stored_at FROM metadata WHERE user_id=? AND kind=? AND id=? AND revision=?",
                             (user, kind, key, revision)).fetchone()
            if row:
                if body != row["descriptor"]:
                    raise Error(409, "METADATA_CONFLICT")
                return False, row["stored_at"]
            self._check_rows(db, user, "metadata")
            stored = now()
            db.execute("INSERT INTO metadata VALUES (?,?,?,?,?,?,?)", (user, kind, key, revision, body, device, stored))
        return True, stored
