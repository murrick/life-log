package com.goodecho.app;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;

final class ReceiverCredentials {
    private static final String ALIAS = "lifelog.receiver.v1";
    final String endpoint, login, password, device;

    ReceiverCredentials(String endpoint, String login, String password, String device) {
        this.endpoint = ReceiverClient.endpoint(endpoint);
        this.login = login;
        this.password = password;
        this.device = device;
    }

    ReceiverClient client() { return new ReceiverClient(endpoint, login, password, device); }

    private static AtomicFile file(Context context) {
        return new AtomicFile(new File(context.getNoBackupFilesDir(), "receiver-credentials"));
    }

    private static SecretKey key(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey existing = (SecretKey) store.getKey(ALIAS, null);
        if (existing != null || !create) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return generator.generateKey();
    }

    static synchronized ReceiverCredentials load(Context context) throws Exception {
        AtomicFile file = file(context);
        if (!file.getBaseFile().exists() && !new File(file.getBaseFile() + ".bak").exists()) return null;
        byte[] bytes = file.readFully();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, Arrays.copyOf(bytes, 12)));
        JSONObject value = new JSONObject(new String(cipher.doFinal(bytes, 12, bytes.length - 12), StandardCharsets.UTF_8));
        return new ReceiverCredentials(value.getString("endpoint"), value.getString("login"),
                value.getString("password"), value.getString("device"));
    }

    synchronized void save(Context context) throws Exception {
        byte[] data = new JSONObject().put("endpoint", endpoint).put("login", login)
                .put("password", password).put("device", device).toString().getBytes(StandardCharsets.UTF_8);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        byte[] ciphertext = cipher.doFinal(data);
        AtomicFile file = file(context);
        FileOutputStream out = file.startWrite();
        try {
            out.write(cipher.getIV());
            out.write(ciphertext);
            out.getFD().sync();
            file.finishWrite(out);
        } catch (Exception failed) {
            file.failWrite(out);
            throw failed;
        }
    }
}
