package com.fongmi.android.tv.offline;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.media3.common.C;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.exoplayer.offline.DownloadCursor;
import androidx.media3.exoplayer.offline.DownloadManager;

import com.fongmi.android.tv.R;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.IOException;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class DownloadListActivity extends AppCompatActivity implements DownloadManager.Listener {

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final Runnable progress = this::updateProgress;
    private OfflineDownloads downloads;
    private ListView list;
    private TextView empty;
    private DownloadAdapter adapter;
    private boolean visible;
    private boolean reading;
    private boolean refreshPending;

    public static void start(Context context) {
        context.startActivity(new Intent(context, DownloadListActivity.class));
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_download_list);
        Toolbar toolbar = findViewById(R.id.download_toolbar);
        toolbar.setTitle(R.string.downloads_title);
        toolbar.setNavigationIcon(R.drawable.ic_control_back);
        toolbar.setNavigationContentDescription(R.string.downloads_back);
        toolbar.setNavigationOnClickListener(view -> finish());
        list = findViewById(R.id.download_list);
        empty = findViewById(R.id.download_empty);
        try {
            downloads = OfflineDownloads.get(this);
        } catch (RuntimeException error) {
            empty.setText(R.string.downloads_load_error);
            empty.setVisibility(View.VISIBLE);
            return;
        }
        adapter = new DownloadAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, row, position, id) -> {
            Download download = adapter.getItem(position);
            if (download != null) showActions(download);
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (downloads == null) return;
        visible = true;
        downloads.manager().addListener(this);
        reload();
        updateProgress();
    }

    @Override
    protected void onStop() {
        visible = false;
        main.removeCallbacks(progress);
        if (downloads != null) downloads.manager().removeListener(this);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        reader.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onInitialized(DownloadManager manager) {
        reload();
    }

    @Override
    public void onDownloadChanged(DownloadManager manager, Download download, Exception error) {
        reload();
    }

    @Override
    public void onDownloadRemoved(DownloadManager manager, Download download) {
        reload();
    }

    @Override
    public void onWaitingForRequirementsChanged(DownloadManager manager, boolean waiting) {
        adapter.notifyDataSetChanged();
    }

    private void reload() {
        if (!visible) return;
        if (reading) {
            refreshPending = true;
            return;
        }
        reading = true;
        reader.execute(() -> {
            List<Download> records = new ArrayList<>();
            try (DownloadCursor cursor = downloads.manager().getDownloadIndex().getDownloads()) {
                while (cursor.moveToNext()) records.add(cursor.getDownload());
                main.post(() -> showRecords(records));
            } catch (IOException | RuntimeException error) {
                main.post(() -> showRecords(null));
            }
        });
    }

    private void showRecords(List<Download> records) {
        reading = false;
        if (!visible) return;
        if (records == null) {
            Toast.makeText(this, R.string.downloads_load_error, Toast.LENGTH_SHORT).show();
        } else {
            records.sort((first, second) -> Long.compare(second.startTimeMs, first.startTimeMs));
            adapter.setNotifyOnChange(false);
            adapter.clear();
            adapter.addAll(records);
            adapter.notifyDataSetChanged();
            list.setEmptyView(empty);
        }
        if (refreshPending) {
            refreshPending = false;
            reload();
        }
    }

    private void updateProgress() {
        if (!visible) return;
        boolean active = downloads.manager().getCurrentDownloads().stream()
                .anyMatch(download -> download.state == Download.STATE_DOWNLOADING);
        if (active) adapter.notifyDataSetChanged();
        main.postDelayed(progress, 1000);
    }

    private void showActions(Download record) {
        Download current = currentRecord(record);
        int state = current.state;
        if (state == Download.STATE_REMOVING || state == Download.STATE_RESTARTING) return;
        int action = switch (state) {
            case Download.STATE_COMPLETED -> R.string.downloads_action_play;
            case Download.STATE_STOPPED -> R.string.downloads_action_resume;
            case Download.STATE_FAILED -> R.string.downloads_action_retry;
            default -> R.string.downloads_action_pause;
        };
        String title = downloads.title(current.request);
        MaterialAlertDialogBuilder dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setItems(new CharSequence[]{getText(action), getText(R.string.downloads_action_remove)}, (view, item) -> {
                    if (item == 1) confirmDelete(current.request.id, title);
                    else performAction(action, current);
                });
        if (state == Download.STATE_FAILED) {
            Toast.makeText(this, R.string.downloads_retry_hint, Toast.LENGTH_LONG).show();
        }
        dialog.show();
    }

    private void performAction(int action, Download record) {
        String id = record.request.id;
        if (action == R.string.downloads_action_play) OfflinePlayerActivity.start(this, id);
        else if (action == R.string.downloads_action_pause) downloads.pause(id);
        else if (action == R.string.downloads_action_resume) downloads.resume(id);
        else if (action == R.string.downloads_action_retry) downloads.retry(record.request);
    }

    private void confirmDelete(String id, String title) {
        new MaterialAlertDialogBuilder(this)
                .setMessage(getString(R.string.downloads_confirm_remove, title))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.downloads_action_remove, (dialog, which) -> downloads.remove(id))
                .show();
    }

    private Download currentRecord(Download record) {
        for (Download current : downloads.manager().getCurrentDownloads()) {
            if (current.request.id.equals(record.request.id)) return current;
        }
        return record;
    }

    private String describe(Download record) {
        int label = switch (record.state) {
            case Download.STATE_COMPLETED -> R.string.downloads_completed;
            case Download.STATE_STOPPED -> R.string.downloads_paused;
            case Download.STATE_FAILED -> R.string.downloads_failed;
            case Download.STATE_REMOVING, Download.STATE_RESTARTING -> R.string.downloads_removing;
            case Download.STATE_DOWNLOADING -> R.string.downloads_active;
            default -> downloads.manager().isWaitingForRequirements()
                    ? R.string.downloads_waiting_network : R.string.downloads_queued;
        };
        String state = getString(label);
        float percent = record.getPercentDownloaded();
        if (record.state != Download.STATE_COMPLETED && percent != C.PERCENTAGE_UNSET) {
            return getString(R.string.downloads_progress, state, NumberFormat.getPercentInstance().format(percent / 100d));
        }
        long bytes = record.getBytesDownloaded();
        return bytes > 0 ? getString(R.string.downloads_progress, state, Formatter.formatShortFileSize(this, bytes)) : state;
    }

    private final class DownloadAdapter extends ArrayAdapter<Download> {

        private DownloadAdapter() {
            super(DownloadListActivity.this, android.R.layout.simple_list_item_2, android.R.id.text1);
        }

        @Override
        public View getView(int position, View recycled, ViewGroup parent) {
            View row = super.getView(position, recycled, parent);
            Download record = currentRecord(getItem(position));
            TextView title = row.findViewById(android.R.id.text1);
            TextView status = row.findViewById(android.R.id.text2);
            title.setText(downloads.title(record.request));
            status.setText(describe(record));
            return row;
        }
    }
}
