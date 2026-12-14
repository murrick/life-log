package com.goodecho.app;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONObject;

/** Invoke the production HTTP client on the JVM against the loopback HTTPS fixture. */
public final class ClientChecks {
    public static void main(String[] args) throws Exception {
        ReceiverClient client = new ReceiverClient(args[0], "alpha", System.getenv("FIXTURE_PASSWORD"), args[1]);
        if ("identity".equals(args[2])) {
            if (!client.owner().equals(args[3])) throw new AssertionError("Wrong identity");
            return;
        }
        try {
            String payload = Files.readString(Path.of(args[6]));
            File audio = args.length == 8 ? new File(args[7]) : null;
            JSONObject data = new JSONObject(payload);
            JSONObject ack = client.send(args[3], args[4], Long.parseLong(args[5]), payload,
                    audio, data.optLong("size_bytes"), data.optString("sha256"));
            if (!args[2].equals("STORED")) throw new AssertionError("ACK was accepted");
            System.out.print(ack.getString("stored_at"));
        } catch (ReceiverClient.Failure rejected) {
            if (!args[2].equals(rejected.code)) throw rejected;
        } catch (java.io.IOException transport) {
            if (!args[2].equals("TRANSPORT")) throw transport;
        }
    }
}
