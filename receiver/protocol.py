"""Strict, bounded validation for REST v1 and its two-part upload framing."""
import datetime as dt
from email.message import Message
import json
import re
import uuid

from .store import Error

JSON_LIMIT = 16384
BLOCK = 65536
MAX_INT = 2**63 - 1
UTC_PATTERN = r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,6})?Z"
LOGIN = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")


def uid(value):
    try:
        if str(uuid.UUID(value)) == value:
            return value
    except (ValueError, AttributeError, TypeError):
        pass
    raise Error(400, "INVALID_UUID")


def integer(value, low=0):
    if type(value) is not int or not low <= value <= MAX_INT:
        raise Error(400, "INVALID_DESCRIPTOR")
    return value


def utc(value):
    if not isinstance(value, str) or not re.fullmatch(UTC_PATTERN, value):
        raise Error(400, "INVALID_DESCRIPTOR")
    try:
        date = dt.datetime.fromisoformat(value[:-1] + "+00:00")
    except ValueError:
        raise Error(400, "INVALID_DESCRIPTOR") from None
    return date


def fields(body, required, optional=()):
    if not isinstance(body, dict) or not set(required) <= body.keys() or body.keys() - set(required) - set(optional):
        raise Error(400, "INVALID_DESCRIPTOR")
    if type(body.get("schema_version")) is not int or body["schema_version"] != 1:
        raise Error(400, "UNSUPPORTED_SCHEMA")


def unique_pairs(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate key")
        result[key] = value
    return result


def invalid_constant(_):
    raise ValueError("nonfinite JSON value")


def decode(raw):
    try:
        return json.loads(raw.decode("utf-8"), object_pairs_hook=unique_pairs,
                          parse_constant=invalid_constant)
    except (UnicodeError, ValueError, RecursionError):
        raise Error(400, "INVALID_JSON") from None


def interval(body, open_ended=False):
    start = utc(body["start_utc"])
    if open_ended and body["end_utc"] is None:
        return
    if utc(body["end_utc"]) < start:
        raise Error(400, "INVALID_DESCRIPTOR")


def upload_descriptor(body, maximums):
    fields(body, ("schema_version", "source", "format", "media_type", "size_bytes", "sha256", "start_utc", "end_utc"),
           ("session_id", "span_id", "start_frame", "frame_count", "sample_rate_hz"))
    for key, pattern in (("format", r"[a-z0-9][a-z0-9._+-]{0,31}"),
                         ("media_type", r"audio/[a-z0-9][a-z0-9.+-]{0,63}"), ("sha256", r"[a-f0-9]{64}")):
        if not isinstance(body[key], str) or not re.fullmatch(pattern, body[key]):
            raise Error(400, "INVALID_DESCRIPTOR")
    source = body["source"]
    if not isinstance(source, str) or source not in maximums:
        raise Error(400, "INVALID_DESCRIPTOR")
    size = integer(body["size_bytes"], 1)
    if size > maximums[source]:
        raise Error(413, "FILE_TOO_LARGE")
    capture = {"session_id", "span_id", "start_frame", "frame_count", "sample_rate_hz"}
    if source == "CAPTURE":
        interval(body)
        if not capture <= body.keys():
            raise Error(400, "INVALID_DESCRIPTOR")
        uid(body["session_id"])
        uid(body["span_id"])
        if integer(body["start_frame"]) + integer(body["frame_count"], 1) > MAX_INT:
            raise Error(400, "INVALID_DESCRIPTOR")
        integer(body["sample_rate_hz"], 1)
    else:
        if capture & body.keys():
            raise Error(400, "INVALID_DESCRIPTOR")
        start = utc(body["start_utc"]) if body["start_utc"] is not None else None
        end = utc(body["end_utc"]) if body["end_utc"] is not None else None
        if start is not None and end is not None and end < start:
            raise Error(400, "INVALID_DESCRIPTOR")
    return body


def metadata(body, kind):
    required = ("schema_version", "kind", "start_utc", "end_utc")
    fields(body, required, ("audio_refs",))
    interval(body, open_ended=True)
    allowed = (("OPEN", "PROVISIONAL_END", "RESUMED", "CLOSED", "INCOMPLETE") if kind == "event"
               else ("NON_SPEECH", "UNKNOWN", "STORAGE_DENIED", "OFF", "CAPTURE_GAP", "DOWNSTREAM_LOSS",
                     "SPEECH", "FALLBACK_UNKNOWN", "AUDIO_UNAVAILABLE", "QUOTA"))
    if body["kind"] not in allowed:
        raise Error(400, "INVALID_DESCRIPTOR")
    refs = body.get("audio_refs", [])
    if not isinstance(refs, list) or len(refs) > 128:
        raise Error(400, "INVALID_DESCRIPTOR")
    for ref in refs:
        if not isinstance(ref, dict) or set(ref) not in ({"object_id"}, {"object_id", "start_frame", "frame_count"}):
            raise Error(400, "INVALID_DESCRIPTOR")
        uid(ref["object_id"])
        if "start_frame" in ref and integer(ref["start_frame"]) + integer(ref["frame_count"], 1) > MAX_INT:
            raise Error(400, "INVALID_DESCRIPTOR")
    return body


def MIME(header, name):
    message = Message()
    message[name] = header
    return message


class Body:
    def __init__(self, stream, length):
        self.stream, self.remaining = stream, length

    def read(self, length):
        count = min(self.remaining, length)
        value = self.stream.read(count)
        self.remaining -= len(value)
        if len(value) != count:
            raise Error(400, "INCOMPLETE_BODY")
        return value

    def line(self, limit, ending=b"\r\n"):
        value = self.stream.readline(min(self.remaining, limit + 1))
        self.remaining -= len(value)
        if len(value) > limit or not value.endswith(ending):
            raise Error(400, "INVALID_MULTIPART")
        return value


class Multipart:
    def __init__(self, body, content_type):
        message = MIME(content_type, "Content-Type")
        boundary = message.get_param("boundary")
        if (message.get_content_type() != "multipart/form-data" or not isinstance(boundary, str)
                or not re.fullmatch(r"[A-Za-z0-9'()+_,./:=?-]{1,70}", boundary)):
            raise Error(415, "INVALID_CONTENT_TYPE")
        self.body = body
        self.delimiter = b"--" + boundary.encode()
        if body.line(80) != self.delimiter + b"\r\n":
            raise Error(400, "INVALID_MULTIPART")

    def part(self, expected):
        headers = {}
        for _ in range(8):
            line = self.body.line(1024)
            if line == b"\r\n":
                break
            key, sep, value = line[:-2].partition(b":")
            key = key.lower()
            if not sep or key not in (b"content-disposition", b"content-type") or key in headers:
                raise Error(400, "INVALID_MULTIPART")
            try:
                headers[key] = value.strip().decode("ascii")
            except UnicodeError:
                raise Error(400, "INVALID_MULTIPART") from None
        else:
            raise Error(400, "INVALID_MULTIPART")
        disposition = MIME(headers.get(b"content-disposition", ""), "Content-Disposition")
        if disposition.get_content_disposition() != "form-data" or disposition.get_param(
                "name", header="content-disposition") != expected:
            raise Error(400, "INVALID_MULTIPART")
        return MIME(headers.get(b"content-type", "application/octet-stream"), "Content-Type").get_content_type()

    def descriptor(self):
        if self.part("descriptor") != "application/json":
            raise Error(415, "INVALID_CONTENT_TYPE")
        data = bytearray()
        while True:
            line = self.body.line(JSON_LIMIT + 2, ending=b"\n")
            if line == self.delimiter + b"\r\n":
                return decode(bytes(data))
            data.extend(line)
            if len(data) > JSON_LIMIT:
                raise Error(413, "DESCRIPTOR_TOO_LARGE")

    def finish(self):
        trailer = b"\r\n" + self.delimiter + b"--\r\n"
        if self.body.remaining != len(trailer) or self.body.read(len(trailer)) != trailer:
            raise Error(422, "SIZE_MISMATCH")
