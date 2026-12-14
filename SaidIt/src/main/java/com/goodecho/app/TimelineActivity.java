package com.goodecho.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

public final class TimelineActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private LocalArchive archive;
    private LinearLayout items;
    private TextView heading;
    private Button previous, next, stop;
    private int offset, query, playback;
    private MediaPlayer player;
    private long playUntil;
    private boolean visible;

    private final Runnable checkPlayback = new Runnable() {
        @Override public void run() {
            if (player == null) return;
            if (player.getCurrentPosition() >= playUntil) stopPlayback();
            else main.postDelayed(this, 30);
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        setTitle(R.string.local_timeline);
        archive = LocalArchive.get(this);
        LinearLayout root = column();
        root.setPadding(16, 12, 16, 12);
        heading = new TextView(this);
        root.addView(heading);
        LinearLayout controls = new LinearLayout(this);
        root.addView(controls);
        button(controls, R.string.local_refresh, v -> refresh());
        button(controls, R.string.local_quota, v -> quota());
        Button sync = new Button(this);
        sync.setText("Синхронизация");
        sync.setOnClickListener(v -> startActivity(new android.content.Intent(this, SyncActivity.class)));
        root.addView(sync);
        stop = button(controls, R.string.local_stop_playback, v -> stopPlayback());
        stop.setEnabled(false);
        ScrollView scroll = new ScrollView(this);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        items = column();
        scroll.addView(items);
        LinearLayout pages = new LinearLayout(this);
        root.addView(pages);
        previous = button(pages, R.string.local_previous, v -> { offset = Math.max(0, offset - 40); refresh(); });
        next = button(pages, R.string.local_next, v -> { offset += 40; refresh(); });
        setContentView(root);
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        refresh();
    }

    @Override protected void onStop() {
        visible = false;
        query++;
        stopPlayback();
        super.onStop();
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private Button button(LinearLayout parent, int text, View.OnClickListener action) {
        Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(action);
        parent.addView(button);
        return button;
    }

    private void refresh() {
        int requested = offset, revision = ++query;
        archive.read(() -> {
            try {
                List<EventIndex.Row> rows = archive.index.page(requested);
                long[] available = new long[rows.size()];
                boolean[] remote = new boolean[rows.size()];
                for (int i = 0; i < rows.size(); i++) {
                    available[i] = archive.index.availableFrames(rows.get(i));
                    remote[i] = archive.index.deliveredWithoutCopy(rows.get(i));
                }
                main.post(() -> {
                    if (visible && query == revision) show(rows, available, remote);
                });
            } catch (RuntimeException error) { message(R.string.local_read_error); }
        });
    }

    private void show(List<EventIndex.Row> rows, long[] available, boolean[] remote) {
        heading.setText(getString(R.string.local_volume, archive.bytes() / 1048576.0,
                archive.quotaMiB(), label(archive.status().name())));
        items.removeAllViews();
        previous.setEnabled(offset > 0);
        next.setEnabled(rows.size() == 40);
        if (rows.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.local_empty);
            items.addView(empty);
        }
        DateFormat date = DateFormat.getDateTimeInstance();
        for (int i = 0; i < rows.size(); i++) {
            EventIndex.Row row = rows.get(i);
            String end = row.end < 0 ? getString(R.string.local_unknown_end) : date.format(new Date(row.end));
            String detail = getString(R.string.local_row, label(row.type), label(row.state),
                    date.format(new Date(row.utc)), end, available[i] / 48000.0);
            boolean imported = row.type.equals("IMPORT");
            if (imported) detail = "Импортировано " + date.format(new Date(row.utc)) + "\nВремя записи неизвестно";
            if (remote[i]) detail += "\nДоставлено · локальная копия удалена";
            TextView text = new TextView(this);
            text.setText(detail);
            text.setPadding(0, 16, 0, 8);
            items.addView(text);
            if (imported && !remote[i]) button(items, R.string.local_fragments, v -> playImport(row.id));
            if (available[i] > 0)
                button(items, R.string.local_fragments, v -> fragments(row, 0));
        }
    }

    private String label(String key) {
        if ("QUOTA".equals(key)) return getString(R.string.local_quota_reached);
        int id = getResources().getIdentifier("local_" + key.toLowerCase(java.util.Locale.ROOT), "string", getPackageName());
        return id == 0 ? key : getString(id);
    }

    private void fragments(EventIndex.Row row, int offset) {
        archive.read(() -> {
            try {
                List<EventIndex.Fragment> fragments = archive.index.fragments(row, offset);
                main.post(() -> {
                    if (!visible) return;
                    List<String> labels = new ArrayList<>();
                    for (int i = 0; i < fragments.size(); i++) {
                        EventIndex.Fragment slice = fragments.get(i);
                        labels.add(getString(R.string.local_fragment, offset + i + 1,
                                (slice.to - slice.from) / 48000.0));
                    }
                    if (fragments.size() == 40) labels.add(getString(R.string.local_next));
                    new AlertDialog.Builder(this).setTitle(R.string.local_fragments)
                            .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                                if (which == fragments.size()) fragments(row, offset + 40);
                                else play(fragments.get(which));
                            }).setNegativeButton(android.R.string.cancel, null).show();
                });
            } catch (RuntimeException error) { message(R.string.local_read_error); }
        });
    }

    private void play(EventIndex.Fragment slice) {
        stopPlayback();
        int request = playback;
        archive.read(() -> {
            try {
                File audio = archive.verified(slice);
                main.post(() -> {
                    if (!visible || request != playback) return;
                    try {
                        MediaPlayer nextPlayer = new MediaPlayer();
                        player = nextPlayer;
                        long start = (slice.from - slice.first + 47) / 48;
                        playUntil = (slice.to - slice.first) / 48;
                        stop.setEnabled(true);
                        nextPlayer.setOnCompletionListener(p -> stopPlayback());
                        nextPlayer.setOnErrorListener((p, what, extra) -> {
                            stopPlayback();
                            message(R.string.local_play_error);
                            return true;
                        });
                        nextPlayer.setOnSeekCompleteListener(p -> startPlayer(p, request));
                        nextPlayer.setOnPreparedListener(p -> {
                            if (request != playback) return;
                            if (start > 0) p.seekTo(start, MediaPlayer.SEEK_CLOSEST);
                            else startPlayer(p, request);
                        });
                        nextPlayer.setDataSource(audio.getAbsolutePath());
                        nextPlayer.prepareAsync();
                    } catch (Exception error) { stopPlayback(); message(R.string.local_play_error); }
                });
            } catch (Exception invalid) { message(R.string.local_play_error); main.post(this::refreshIfVisible); }
        });
    }

    private void playImport(String id) {
        stopPlayback();
        int request = playback;
        try {
            if (archive.index.importHash(id) == null) return;
            MediaPlayer nextPlayer = new MediaPlayer();
            player = nextPlayer;
            playUntil = Long.MAX_VALUE;
            stop.setEnabled(true);
            nextPlayer.setOnCompletionListener(p -> stopPlayback());
            nextPlayer.setOnErrorListener((p, what, extra) -> {
                stopPlayback();
                message(R.string.local_play_error);
                return true;
            });
            nextPlayer.setOnPreparedListener(p -> startPlayer(p, request));
            nextPlayer.setDataSource(archive.importedFile(id).getAbsolutePath());
            nextPlayer.prepareAsync();
        } catch (Exception error) { stopPlayback(); message(R.string.local_play_error); }
    }

    private void startPlayer(MediaPlayer current, int request) {
        if (request != playback || current != player) return;
        current.start();
        main.post(checkPlayback);
    }

    private void stopPlayback() {
        playback++;
        main.removeCallbacks(checkPlayback);
        if (player != null) {
            player.release();
            player = null;
        }
        stop.setEnabled(false);
    }

    private void refreshIfVisible() { if (visible) refresh(); }

    private void message(int message) {
        main.post(() -> { if (visible) Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); });
    }

    private void quota() {
        EditText amount = new EditText(this);
        amount.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        amount.setText(Integer.toString(archive.quotaMiB()));
        amount.setSelectAllOnFocus(true);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(R.string.local_quota)
                .setView(amount).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                int mib = Integer.parseInt(amount.getText().toString());
                if (mib < 1 || mib > 32768) throw new NumberFormatException();
                getSharedPreferences(SaidIt.PACKAGE_NAME, MODE_PRIVATE).edit()
                        .putInt(LocalArchive.QUOTA_KEY, mib).apply();
                dialog.dismiss();
                refresh();
            } catch (NumberFormatException e) { amount.setError(getString(R.string.local_quota_range)); }
        });
    }
}
