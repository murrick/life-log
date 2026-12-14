package com.goodecho.app;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Locale;

final class ManualAudioImport {
    private static final long MIB = 1024 * 1024;

    static final class Rejected extends IOException {
        Rejected(String message) { super(message); }
    }

    static void save(Context context, LocalArchive archive, Uri uri, String offeredType) throws Exception {
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) throw new Rejected("Выберите файл через Android.");
        ContentResolver resolver = context.getContentResolver();
        String type = resolver.getType(uri);
        String extension = "";
        long declared = -1;
        try (Cursor row = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                null, null, null)) {
            if (row != null && row.moveToFirst()) {
                String name = row.getString(0);
                if (name != null && name.lastIndexOf('.') >= 0)
                    extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                if (!row.isNull(1)) declared = row.getLong(1);
            }
        }
        if (!audioType(type)) type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        if (!audioType(type)) type = offeredType;
        if (!audioType(type)) throw new Rejected("Не удалось определить формат аудио.");
        if (!extension.matches("[a-z0-9][a-z0-9._+-]{0,31}")) extension = type.substring(6, Math.min(type.length(), 38));

        long max = (long) SyncEngine.settings(context).getInt("import_mib", 512) * MIB;
        if (declared > max) throw new Rejected("Файл превышает лимит импорта.");
        long allowed = archive.storageTask(() -> archive.reserveImport(max)).get();
        String id = EventIndex.id();
        File file = archive.importedFile(id), partial = new File(file.getParentFile(), id + ".part");
        boolean published = false;
        try {
            if (allowed == 0 || declared > allowed) throw new Rejected("Недостаточно места в локальной квоте.");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long bytes = 0;
            try (InputStream input = resolver.openInputStream(uri);
                 FileOutputStream output = new FileOutputStream(partial)) {
                if (input == null) throw new IOException("Source unavailable");
                byte[] buffer = new byte[ReceiverClient.BLOCK];
                for (int n; (n = input.read(buffer)) != -1;) {
                    bytes += n;
                    if (bytes > allowed) throw new Rejected("Исчерпан лимит файла или локальная квота.");
                    digest.update(buffer, 0, n);
                    output.write(buffer, 0, n);
                    archive.importProgress(bytes);
                }
                if (bytes == 0 || declared >= 0 && bytes != declared) throw new Rejected("Источник пуст или передал неполный файл.");
                output.getFD().sync();
            }
            if (!partial.renameTo(file)) throw new IOException("Import publish failed");
            LocalArchive.syncDirectory(file.getParentFile());
            new DeliveryStore(archive.index).addImport(id, System.currentTimeMillis(), bytes, hex(digest.digest()), type, extension);
            published = true;
        } finally {
            try {
                Files.deleteIfExists(partial.toPath());
                if (!published && file.exists()) {
                    try (Cursor row = archive.index.getReadableDatabase().rawQuery("SELECT 1 FROM manual_audio WHERE id=?",
                            new String[]{id})) {
                        if (!row.moveToFirst()) Files.deleteIfExists(file.toPath());
                    }
                }
            }
            finally { archive.storageTask(() -> { archive.releaseImport(); return null; }).get(); }
        }
    }

    private static boolean audioType(String type) {
        return type != null && type.matches("audio/[a-z0-9][a-z0-9.+-]{0,63}");
    }

    private static String hex(byte[] digest) {
        StringBuilder text = new StringBuilder(64);
        for (byte value : digest) text.append(Character.forDigit((value & 255) >>> 4, 16))
                .append(Character.forDigit(value & 15, 16));
        return text.toString();
    }
}
