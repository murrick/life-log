"""Bounded TLS listener for the local B07-A candidate."""
import argparse
import base64
from collections import OrderedDict
import getpass
import hashlib
from http.server import BaseHTTPRequestHandler, HTTPServer
import os
import re
import socket
import socketserver
import sqlite3
import ssl
import sys
import threading
import time
import uuid

from . import protocol as p
from .store import Error, GIB, Store, canonical

MIB = 1024**2
OBJECT = re.compile(r"/api/v1/objects/([^/]+)")
STATUS = re.compile(r"/api/v1/objects/([^/]+)/status")
EVENT = re.compile(r"/api/v1/events/([^/]+)/revisions/([0-9]{1,19})")
OBSERVATION = re.compile(r"/api/v1/observations/([^/]+)")


class Failures:
    def __init__(self):
        self.entries = OrderedDict()
        self.lock = threading.Lock()

    def blocked(self, ip):
        with self.lock:
            until, count = self.entries.get(ip, (0, 0))
            return until > time.monotonic() and count >= 8

    def record(self, ip):
        with self.lock:
            now = time.monotonic()
            until, count = self.entries.pop(ip, (0, 0))
            self.entries[ip] = (until, count + 1) if until > now else (now + 60, 1)
            if len(self.entries) > 1024:
                self.entries.popitem(last=False)


class Receiver(socketserver.ThreadingMixIn, HTTPServer):
    daemon_threads = False
    request_queue_size = 16

    def __init__(self, host, port, store, tls, maximums, workers=8, deadline=1800):
        self.store, self.tls, self.maximums = store, tls, maximums
        self.slots = threading.BoundedSemaphore(workers)
        self.hash_slots = threading.BoundedSemaphore(2)
        self.failures = Failures()
        self.deadline = deadline
        super().__init__((host, port), Handler)

    def process_request(self, request, address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, address):
        tls_socket = None
        try:
            request.settimeout(10)
            tls_socket = self.tls.wrap_socket(request, server_side=True, do_handshake_on_connect=False)
            with tls_socket:
                header_timer = deadline_timer(tls_socket, 15)
                try:
                    tls_socket.do_handshake()
                    # The handler cancels the header timer on the first recognized request.
                    self.RequestHandlerClass(tls_socket, address, self, header_timer)
                finally:
                    header_timer.cancel()
        except OSError:
            pass
        except Exception:
            # No exception payload or request target is written to diagnostics.
            print("receiver: connection processing failed", file=sys.stderr)
        finally:
            request.close()
            self.slots.release()


def deadline_timer(sock, seconds):
    def expire():
        try:
            sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
    timer = threading.Timer(seconds, expire)
    timer.daemon = True
    timer.start()
    return timer


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    wbufsize = p.BLOCK

    def __init__(self, request, address, server, header_timer):
        self.header_timer = header_timer
        self.request_body = None
        super().__init__(request, address, server)

    def log_message(self, *_):
        pass

    def send_error(self, code, message=None, explain=None):
        self.reply(code, {"error": "HTTP_REQUEST_REJECTED"})

    def handle_expect_100(self):
        self.send_error(417)
        return False

    def reply(self, status, value):
        data = canonical(value).encode("ascii")
        self.close_connection = True
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        if status == 401:
            self.send_header("WWW-Authenticate", 'Basic realm="LifeLog", charset="UTF-8"')
        if status in (429, 503):
            self.send_header("Retry-After", "60" if status == 429 else "2")
        self.end_headers()
        self.wfile.write(data)
        self.wfile.flush()

    def header(self, name, default=None):
        values = self.headers.get_all(name, [])
        if len(values) > 1:
            raise Error(400, "DUPLICATE_HEADER")
        return values[0] if values else default

    def auth(self):
        server = self.server
        ip = self.client_address[0]
        if server.failures.blocked(ip):
            raise Error(429, "AUTH_RATE_LIMIT")
        header = self.header("Authorization", "")
        try:
            scheme, token = header.split(" ", 1)
            if scheme.lower() != "basic" or len(token) > 512:
                raise ValueError()
            login, password = base64.b64decode(token, validate=True).split(b":", 1)
            login = login.decode("ascii")
            if not p.LOGIN.fullmatch(login) or not 1 <= len(password) <= 256:
                raise ValueError()
        except (UnicodeError, ValueError):
            server.failures.record(ip)
            raise Error(401, "INVALID_CREDENTIALS") from None
        try:
            device = p.uid(self.header("X-Device-ID"))
        except Error:
            device = None
        if not server.hash_slots.acquire(blocking=False):
            raise Error(503, "AUTH_BUSY")
        try:
            return server.store.authenticate(login, password, device), device
        except Error:
            server.failures.record(ip)
            raise
        finally:
            server.hash_slots.release()

    def body(self, maximum):
        if self.header("Transfer-Encoding") is not None:
            raise Error(400, "TRANSFER_ENCODING_UNSUPPORTED")
        length = self.header("Content-Length", "")
        if not re.fullmatch(r"[0-9]{1,12}", length):
            raise Error(411, "LENGTH_REQUIRED")
        size = int(length)
        if size > maximum:
            raise Error(413, "BODY_TOO_LARGE")
        self.request_body = p.Body(self.rfile, size)
        return self.request_body

    def drain_rejected_body(self):
        # A client may already have sent its body. A short streaming drain avoids
        # resetting the TCP connection with unread bytes after the error reply.
        body = self.request_body
        if body is None or not body.remaining:
            return
        timer = deadline_timer(self.connection, 2)
        try:
            while body.remaining:
                body.read(p.BLOCK)
        except (Error, OSError):
            pass
        finally:
            timer.cancel()

    def upload(self, user, device, key):
        store = self.server.store
        body = self.body(max(self.server.maximums.values()) + p.JSON_LIMIT + 8192)
        form = p.Multipart(body, self.header("Content-Type", ""))
        descriptor = p.upload_descriptor(form.descriptor(), self.server.maximums)
        content_type = form.part("file")
        if content_type not in (descriptor["media_type"], "application/octet-stream"):
            raise Error(415, "AUDIO_TYPE_MISMATCH")
        size = descriptor["size_bytes"]
        trailer_size = len(form.delimiter) + 6
        if body.remaining != size + trailer_size:
            raise Error(422, "SIZE_MISMATCH")
        old, token = store.reserve(user, device, key, descriptor)
        try:
            digest = hashlib.sha256()
            if token:
                with store.object_path(token, "part").open("xb") as file:
                    self.receive(body, size, digest, file)
                    form.finish()
                    self.verify_hash(digest, descriptor)
                    file.flush()
                    os.fsync(file.fileno())
                row = store.commit_audio(token)
                token = None
            else:
                self.receive(body, size, digest)
                form.finish()
                self.verify_hash(digest, descriptor, repeated=True)
                store.check_file(old)
                row = old
        finally:
            if token:
                store.discard(token)
        self.reply(200 if old else 201, store.ack(row))

    @staticmethod
    def receive(body, size, digest, file=None):
        remaining = size
        while remaining:
            piece = body.read(min(remaining, p.BLOCK))
            digest.update(piece)
            if file:
                file.write(piece)
            remaining -= len(piece)

    @staticmethod
    def verify_hash(digest, descriptor, repeated=False):
        if digest.hexdigest() != descriptor["sha256"]:
            if repeated:
                raise Error(409, "OBJECT_CONFLICT")
            raise Error(422, "HASH_MISMATCH")

    def route(self):
        if self.command == "GET" and self.path == "/api/v1/health":
            self.reply(200, {"status": "OK"})
            return
        user, device = self.auth()
        store, owner = self.server.store, user["user_id"]
        if self.command == "GET":
            if self.path == "/api/v1/me":
                self.reply(200, {**user, "device_id": device})
                return
            if self.path == "/api/v1/usage":
                self.reply(200, {**store.usage(owner), "quota_bytes": user["quota_bytes"]})
                return
            match = STATUS.fullmatch(self.path)
            if match:
                self.reply(200, store.ack(store.status(owner, p.uid(match[1]))))
                return
        if self.command == "PUT":
            match = OBJECT.fullmatch(self.path)
            if match:
                self.upload(user, device, p.uid(match[1]))
                return
            match = EVENT.fullmatch(self.path) or OBSERVATION.fullmatch(self.path)
            if match:
                key = p.uid(match[1])
                kind = "event" if match.lastindex == 2 else "observation"
                revision = p.integer(int(match[2]), 1) if kind == "event" else 0
                if revision and str(revision) != match[2]:
                    raise Error(400, "INVALID_REVISION")
                if p.MIME(self.header("Content-Type", "application/octet-stream"),
                          "Content-Type").get_content_type() != "application/json":
                    raise Error(415, "INVALID_CONTENT_TYPE")
                body = self.body(p.JSON_LIMIT)
                value = p.metadata(p.decode(body.read(p.JSON_LIMIT)), kind)
                created, stored = store.put_metadata(owner, device, kind, key, revision, value)
                result = {"id": key, "status": "STORED", "stored_at": stored}
                if revision:
                    result["revision"] = revision
                self.reply(201 if created else 200, result)
                return
        raise Error(404, "ROUTE_NOT_FOUND")

    def handle_api(self):
        self.header_timer.cancel()
        self.close_connection = True
        timer = deadline_timer(self.connection, self.server.deadline)
        try:
            if sum(len(k) + len(v) for k, v in self.headers.items()) > 16384:
                raise Error(431, "HEADERS_TOO_LARGE")
            self.route()
        except Error as error:
            self.reply(error.status, {"error": error.code})
            self.drain_rejected_body()
        except (OSError, sqlite3.Error):
            self.reply(503, {"error": "STORAGE_OR_TRANSPORT_ERROR"})
        finally:
            timer.cancel()

    do_GET = handle_api
    do_PUT = handle_api


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description="LifeLog local HTTPS receiver")
    parser.add_argument("--root", required=True)
    commands = parser.add_subparsers(dest="command", required=True)
    serve = commands.add_parser("serve")
    serve.add_argument("--host", default="127.0.0.1")
    serve.add_argument("--port", type=int, default=9443)
    serve.add_argument("--cert", required=True)
    serve.add_argument("--key", required=True)
    serve.add_argument("--capture-limit-mib", type=int, default=64)
    serve.add_argument("--import-limit-mib", type=int, default=512)
    serve.add_argument("--deadline", type=int, default=1800)
    create = commands.add_parser("create-user")
    create.add_argument("login")
    create.add_argument("display_name")
    create.add_argument("--quota-bytes", type=int, default=5 * GIB)
    device = commands.add_parser("add-device")
    device.add_argument("login")
    device.add_argument("--id", default=None)
    state = commands.add_parser("set-status")
    state.add_argument("login")
    state.add_argument("state", choices=("ACTIVE", "DISABLED"))
    args = parser.parse_args()
    store = Store(args.root)
    try:
        if args.command == "serve":
            if not (1 <= args.capture_limit_mib <= 4096 and 1 <= args.import_limit_mib <= 4096
                    and 1 <= args.deadline <= 3600):
                parser.error("limits out of range")
            tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            tls.minimum_version = ssl.TLSVersion.TLSv1_2
            tls.load_cert_chain(args.cert, args.key)
            with Receiver(args.host, args.port, store, tls, {
                "CAPTURE": args.capture_limit_mib * MIB, "MANUAL_IMPORT": args.import_limit_mib * MIB,
            }, deadline=args.deadline) as receiver:
                print(f"Listening on {receiver.server_address[0]}:{receiver.server_address[1]}", flush=True)
                try:
                    receiver.serve_forever()
                except KeyboardInterrupt:
                    pass
        elif args.command == "create-user":
            if (not p.LOGIN.fullmatch(args.login) or not 1 <= len(args.display_name.strip()) <= 128
                    or not 1 <= args.quota_bytes <= p.MAX_INT):
                parser.error("invalid user descriptor")
            if not sys.stdin.isatty():
                parser.error("password entry requires a terminal")
            password = getpass.getpass().encode()
            if not 12 <= len(password) <= 256 or password != getpass.getpass("Repeat password: ").encode():
                parser.error("password length or confirmation is invalid")
            print(store.create_user(args.login, args.display_name, password, args.quota_bytes))
        elif args.command == "add-device":
            print(store.add_device(args.login, p.uid(args.id) if args.id else str(uuid.uuid4())))
        else:
            store.set_status(args.login, args.state)
    except Error as error:
        parser.exit(1, error.code + "\n")
    except sqlite3.IntegrityError:
        parser.exit(1, "ACCOUNT_OR_DEVICE_CONFLICT\n")
    finally:
        store.close()


if __name__ == "__main__":
    main()
