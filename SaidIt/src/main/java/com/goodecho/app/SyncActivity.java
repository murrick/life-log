package com.goodecho.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

public final class SyncActivity extends Activity {
    private static final int PICK_AUDIO = 1;
    private static final java.util.concurrent.ExecutorService READS = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView status;
    private boolean visible;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!visible) return;
            Context context = getApplicationContext();
            READS.execute(() -> {
                String text;
                try {
                    android.content.SharedPreferences prefs = SyncEngine.settings(context);
                    text = "Receiver: " + prefs.getString("receiver_status", "Не настроен") + "\n"
                            + new DeliveryStore(LocalArchive.get(context).index).summary();
                    String cleanup = prefs.getString("cleanup_error", null);
                    if (cleanup != null) text += "\n" + cleanup;
                    String importing = prefs.getString("import_error", null);
                    if (importing != null) text += "\n" + importing;
                    text += prefs.getBoolean("purge", false) ? "\nПолитика: PURGE_AFTER_ACK" : "\nПолитика: RETAIN";
                } catch (RuntimeException error) { text = "Локальный индекс недоступен"; }
                String result = text;
                main.post(() -> {
                    if (visible) {
                        status.setText(result);
                        main.postDelayed(refresh, 2000);
                    }
                });
            });
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        setTitle("Синхронизация LifeLog");
        LinearLayout root = column();
        root.setPadding(24, 24, 24, 24);
        status = new TextView(this);
        root.addView(status);
        button(root, "Настройки подключения", this::credentials);
        button(root, "Синхронизировать", () -> {
            SyncEngine.schedule(this, true);
            notice("Синхронизация запланирована при наличии сети");
        });
        button(root, "Импортировать аудио", () -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .setType("audio/*").addCategory(Intent.CATEGORY_OPENABLE), PICK_AUDIO));
        Switch purge = new Switch(this);
        purge.setText("Удалять локальные копии после подтверждения");
        purge.setChecked(SyncEngine.settings(this).getBoolean("purge", false));
        purge.setOnCheckedChangeListener((view, enabled) -> {
            if (!enabled) {
                SyncEngine.settings(this).edit().putBoolean("purge", false).apply();
                return;
            }
            AlertDialog confirmation = new AlertDialog.Builder(this).setTitle("Удалять доставленные копии?")
                    .setMessage("LifeLog удалит принадлежащие ему копии после записи проверенного подтверждения. "
                            + "Удалённые копии нельзя прослушать с телефона.")
                    .setNegativeButton(android.R.string.cancel, (dialog, which) -> purge.setChecked(false))
                    .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                        SyncEngine.settings(this).edit().putBoolean("purge", true).apply();
                        SyncEngine.restoreCleanup(this);
                    }).create();
            confirmation.setOnCancelListener(dialog -> purge.setChecked(false));
            confirmation.show();
        });
        root.addView(purge);
        button(root, "Лимит файла импорта", this::importLimit);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
        SyncEngine.schedule(this, false);
        SyncEngine.restoreCleanup(this);
        if (saved == null && Intent.ACTION_SEND.equals(getIntent().getAction())) {
            Uri uri = getIntent().getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) askImport(uri, getIntent().getType());
        }
    }

    @Override protected void onStart() { super.onStart(); visible = true; main.post(refresh); }
    @Override protected void onStop() { visible = false; main.removeCallbacks(refresh); super.onStop(); }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_AUDIO && result == RESULT_OK && data != null && data.getData() != null)
            askImport(data.getData(), null);
    }

    private void askImport(Uri uri, String type) {
        new AlertDialog.Builder(this).setTitle("Импортировать аудио?")
                .setMessage("LifeLog создаст свою копию. При настроенном подключении она будет поставлена в очередь для отправки на Receiver.")
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    Context app = getApplicationContext();
                    // A single import worker owns its temporary file and quota reservation.
                    SyncEngine.IMPORT.execute(() -> {
                        try {
                            ManualAudioImport.save(app, LocalArchive.get(app), uri, type);
                            SyncEngine.schedule(app, true);
                            main.post(() -> notice("Копия сохранена и поставлена в очередь"));
                        } catch (Exception failure) {
                            String reason = failure instanceof ManualAudioImport.Rejected ? failure.getMessage()
                                    : "Источник или хранилище недоступны";
                            main.post(() -> notice("Не удалось импортировать. " + reason));
                        }
                    });
                }).show();
    }

    private void credentials() {
        Context app = getApplicationContext();
        READS.execute(() -> {
            ReceiverCredentials found;
            try { found = ReceiverCredentials.load(app); }
            catch (Exception error) { found = null; }
            ReceiverCredentials stored = found;
            main.post(() -> { if (visible) credentialDialog(stored); });
        });
    }

    private void credentialDialog(ReceiverCredentials stored) {
        LinearLayout fields = column();
        EditText url = field(fields, "https://receiver.example:9443", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText login = field(fields, "Логин", InputType.TYPE_CLASS_TEXT);
        EditText key = field(fields, "Пароль", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText device = field(fields, "Device UUID из Receiver CLI", InputType.TYPE_CLASS_TEXT);
        if (stored != null) {
            url.setText(stored.endpoint); login.setText(stored.login); device.setText(stored.device);
        }
        AlertDialog confirm = new AlertDialog.Builder(this).setTitle("Подключение к Receiver").setView(fields)
                .setMessage("Проверка отправит только данные входа. После проверки очередь закрепляется за этим Receiver и владельцем.")
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton("Проверить и сохранить", null).create();
        confirm.show();
        confirm.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            ReceiverCredentials candidate;
            try {
                candidate = new ReceiverCredentials(url.getText().toString(), login.getText().toString(),
                        key.getText().toString(), device.getText().toString().trim());
                candidate.client();
            } catch (IllegalArgumentException invalid) {
                notice("Укажите HTTPS-адрес, логин, пароль и Device UUID");
                return;
            }
            key.setText("");
            confirm.dismiss();
            Context app = getApplicationContext();
            SyncEngine.NETWORK.execute(() -> {
                String message;
                try { SyncEngine.configure(app, candidate); message = "Receiver проверен. Синхронизация включена."; }
                catch (ReceiverClient.Failure rejected) { message = "Receiver: " + rejected.code; }
                catch (Exception failure) { message = "Подключение или защищённое хранилище недоступно"; }
                String result = message;
                main.post(() -> notice(result));
            });
        });
    }

    private void importLimit() {
        LinearLayout fields = column();
        EditText value = field(fields, "МиБ", InputType.TYPE_CLASS_NUMBER);
        value.setText(Integer.toString(SyncEngine.settings(this).getInt("import_mib", 512)));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Максимальный размер файла, МиБ")
                .setView(fields).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            try {
                int mib = Integer.parseInt(value.getText().toString());
                if (mib < 1 || mib > 32768) throw new NumberFormatException();
                SyncEngine.settings(this).edit().putInt("import_mib", mib).apply();
                dialog.dismiss();
            } catch (NumberFormatException invalid) { value.setError("Укажите число от 1 до 32 768"); }
        });
    }

    private void notice(String text) {
        if (visible) Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private EditText field(LinearLayout root, String hint, int type) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setInputType(type);
        field.setSingleLine(true);
        field.setSaveEnabled(false);
        field.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        root.addView(field);
        return field;
    }

    private void button(LinearLayout parent, String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> action.run());
        parent.addView(button);
    }
}
