package com.goodecho.app;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;

final class ReceiverClient {
    static final int BLOCK = 64 * 1024;
    private static final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread timer = new Thread(task, "LifeLog-RequestDeadline");
        timer.setDaemon(true);
        return timer;
    });
    private final String endpoint, authorization, device;
    private volatile boolean cancelled;
    private volatile HttpsURLConnection active;

    static final class Failure extends IOException {
        final String code;
        final boolean temporary;

        Failure(String code, boolean temporary) {
            super(code);
            this.code = code;
            this.temporary = temporary;
        }
    }

    ReceiverClient(String endpoint, String login, String password, String device) {
        this.endpoint = endpoint(endpoint);
        if (login.isEmpty() || login.contains(":") || password.isEmpty() || !uuid(device))
            throw new IllegalArgumentException("Invalid Receiver credentials");
        this.device = device;
        authorization = "Basic " + Base64.getEncoder().encodeToString(utf8(login + ":" + password));
    }

    static String endpoint(String value) {
        URI uri = URI.create(value.trim());
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getPort() > 65535
                || !(uri.getRawPath().isEmpty() || uri.getRawPath().equals("/")))
            throw new IllegalArgumentException("Use an HTTPS origin");
        return "https://" + uri.getHost().toLowerCase(java.util.Locale.ROOT)
                + (uri.getPort() == -1 || uri.getPort() == 443 ? "" : ":" + uri.getPort());
    }

    static boolean uuid(String value) {
        return value != null && value.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    }

    static boolean utc(String value) {
        if (value == null || !value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,6})?Z"))
            return false;
        try { Instant.parse(value); return true; }
        catch (DateTimeParseException invalid) { return false; }
    }

    String owner() throws IOException {
        JSONObject me = exchange("GET", "me", null, null, null, 0, null);
        String owner = me.optString("user_id");
        if (!uuid(owner) || !device.equals(me.optString("device_id")) || !"ACTIVE".equals(me.optString("status")))
            throw new Failure("INVALID_IDENTITY", false);
        return owner;
    }

    JSONObject send(String kind, String id, long revision, String payload, File audio, long bytes, String hash)
            throws IOException {
        JSONObject ack;
        if ("audio".equals(kind)) {
            if (audio == null || !audio.isFile() || audio.length() != bytes)
                throw new Failure("LOCAL_AUDIO_UNAVAILABLE", false);
            String delimiter = "lifelog-" + UUID.randomUUID();
            byte[] head = utf8("--" + delimiter + "\r\nContent-Disposition: form-data; name=\"descriptor\"\r\n"
                    + "Content-Type: application/json\r\n\r\n" + payload + "\r\n--" + delimiter
                    + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio\"\r\n"
                    + "Content-Type: application/octet-stream\r\n\r\n");
            ack = exchange("PUT", "objects/" + id, "multipart/form-data; boundary=" + delimiter,
                    head, audio, bytes, utf8("\r\n--" + delimiter + "--\r\n"));
            if (!id.equals(ack.opt("object_id")) || !hash.equals(ack.opt("sha256")) || !integer(ack, "size_bytes", bytes))
                throw new Failure("INVALID_ACK", false);
        } else {
            String path = "event".equals(kind) ? "events/" + id + "/revisions/" + revision : "observations/" + id;
            ack = exchange("PUT", path, "application/json", utf8(payload), null, 0, null);
            if (!id.equals(ack.opt("id")) || ("event".equals(kind) && !integer(ack, "revision", revision)))
                throw new Failure("INVALID_ACK", false);
        }
        if (!"STORED".equals(ack.opt("status")) || !utc(ack.optString("stored_at")))
            throw new Failure("INVALID_ACK", false);
        return ack;
    }

    private static boolean integer(JSONObject data, String key, long expected) {
        Object value = data.opt(key);
        return (value instanceof Integer || value instanceof Long) && ((Number) value).longValue() == expected;
    }

    void cancel() {
        cancelled = true;
        HttpsURLConnection connection = active;
        if (connection != null) connection.disconnect();
    }

    private void checkCancelled() throws IOException {
        if (cancelled || Thread.currentThread().isInterrupted()) throw new IOException("Cancelled");
    }

    private JSONObject exchange(String method, String path, String contentType, byte[] head, File file, long length,
                                byte[] tail) throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) URI.create(endpoint + "/api/v1/" + path).toURL().openConnection();
        active = connection;
        ScheduledFuture<?> deadline = deadlines.schedule(connection::disconnect, 25, TimeUnit.MINUTES);
        try {
            checkCancelled();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(15000);
            connection.setRequestMethod(method);
            connection.setRequestProperty("Authorization", authorization);
            connection.setRequestProperty("X-Device-ID", device);
            IOException writeFailure = null;
            if (head != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", contentType);
                connection.setFixedLengthStreamingMode(head.length + length + (tail == null ? 0 : tail.length));
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(head);
                    if (file != null) {
                        try (InputStream in = new FileInputStream(file)) {
                            byte[] buffer = new byte[BLOCK];
                            long remaining = length;
                            while (remaining > 0) {
                                checkCancelled();
                                int count = in.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                                if (count < 0) throw new IOException("Local audio changed");
                                out.write(buffer, 0, count);
                                remaining -= count;
                            }
                        }
                    }
                    if (tail != null) out.write(tail);
                } catch (javax.net.ssl.SSLHandshakeException invalidTls) { throw invalidTls; }
                catch (IOException interrupted) { writeFailure = interrupted; }
            }
            int status;
            try { status = connection.getResponseCode(); }
            catch (IOException missingResponse) {
                if (writeFailure != null) throw writeFailure;
                throw missingResponse;
            }
            if (status < 100 && writeFailure != null) throw writeFailure;
            if (status < 100) throw new IOException("Missing response");
            if (status != 200 && !(method.equals("PUT") && status == 201)) {
                JSONObject body;
                try { body = readJson(connection.getErrorStream()); }
                catch (Failure invalidErrorBody) { body = new JSONObject(); }
                throw httpFailure(status, body.optString("error"));
            }
            if (writeFailure != null) throw writeFailure;
            return readJson(connection.getInputStream());
        } finally {
            deadline.cancel(false);
            active = null;
            connection.disconnect();
        }
    }

    private static Failure httpFailure(int status, String code) {
        switch (code) {
            case "STORED_FILE_UNAVAILABLE": case "OBJECT_CONFLICT": case "METADATA_CONFLICT":
            case "QUOTA_EXCEEDED": case "RECORD_LIMIT": case "USER_DISABLED": case "DEVICE_NOT_ALLOWED":
            case "INVALID_CREDENTIALS": case "INVALID_DESCRIPTOR": case "INVALID_UUID": case "INVALID_REVISION":
            case "FILE_TOO_LARGE": case "BODY_TOO_LARGE": case "DESCRIPTOR_TOO_LARGE":
            case "SIZE_MISMATCH": case "HASH_MISMATCH":
                return new Failure(code, false);
            case "UPLOAD_IN_PROGRESS": case "AUTH_BUSY": case "AUTH_RATE_LIMIT": case "STORAGE_OR_TRANSPORT_ERROR":
                return new Failure(code, true);
            default:
                return new Failure("HTTP_" + status, status == 408 || status == 429 || status >= 500 && status != 507);
        }
    }

    private static JSONObject readJson(InputStream stream) throws IOException {
        if (stream == null) throw new Failure("INVALID_ACK", false);
        try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            for (int n; (n = in.read(buffer)) != -1;) {
                if (out.size() + n > 8192) throw new Failure("INVALID_ACK", false);
                out.write(buffer, 0, n);
            }
            try { return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8)); }
            catch (JSONException malformed) { throw new Failure("INVALID_ACK", false); }
        }
    }

    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }
}
