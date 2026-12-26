package com.fongmi.download;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.media3.exoplayer.offline.Download;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Network, concurrency and storage preferences for offline downloads. */
public final class DownloadSettingsActivity extends AppCompatActivity {

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final OfflineSpeedMonitor.Listener speedListener = this::bindSpeed;

    private OfflineDownloads downloads;
    private OfflineSeriesStore series;
    private MaterialSwitch wifiSwitch;
    private MaterialSwitch followAutoSwitch;
    private TextView parallelValue;
    private TextView clearCount;
    private TextView speedValue;
    private boolean binding;

    public static void start(Context context) {
        context.startActivity(new Intent(context, DownloadSettingsActivity.class));
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_download_settings);
        findViewById(R.id.settings_back).setOnClickListener(view -> finish());
        wifiSwitch = findViewById(R.id.wifi_switch);
        followAutoSwitch = findViewById(R.id.follow_auto_switch);
        parallelValue = findViewById(R.id.parallel_value);
        clearCount = findViewById(R.id.clear_count);
        speedValue = findViewById(R.id.speed_value);
        OfflineSpeedUi.bindTotal(speedValue, OfflineSpeedMonitor.emptySnapshot());
        findViewById(R.id.parallel_row).setOnClickListener(view -> showParallelDialog());
        findViewById(R.id.clear_row).setOnClickListener(view -> clearAll());
        try {
            downloads = OfflineDownloads.get(this);
        } catch (RuntimeException ignored) {
            downloads = null;
        }
        try {
            series = new OfflineSeriesStore(this);
        } catch (RuntimeException ignored) {
            series = null;
        }
        wifiSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (binding) return;
            if (downloads != null) downloads.setWifiOnly(checked);
            else OfflineDownloadSettings.get(this).setWifiOnly(checked);
        });
        followAutoSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (binding) return;
            if (downloads != null) downloads.settings().setFollowAutoCheck(checked);
            else OfflineDownloadSettings.get(this).setFollowAutoCheck(checked);
            OfflineFollowScheduler.sync(this);
        });
        refresh();
    }

    @Override
    protected void onStart() {
        super.onStart();
        OfflineSpeedMonitor.get().addListener(downloads, speedListener);
        countItems();
    }

    @Override
    protected void onStop() {
        OfflineSpeedMonitor.get().removeListener(speedListener);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        OfflineSpeedMonitor.get().removeListener(speedListener);
        reader.shutdownNow();
        super.onDestroy();
    }

    private void bindSpeed(TransferSpeedSampler.Snapshot snapshot) {
        OfflineSpeedUi.bindTotal(speedValue, snapshot);
    }

    private void refresh() {
        OfflineDownloadSettings settings = downloads != null
                ? downloads.settings() : OfflineDownloadSettings.get(this);
        binding = true;
        wifiSwitch.setChecked(settings.wifiOnly());
        followAutoSwitch.setChecked(settings.followAutoCheck());
        binding = false;
        parallelValue.setText(getString(R.string.downloads_parallel_value, settings.maxParallel()));
    }

    private void showParallelDialog() {
        OfflineDownloadSettings settings = downloads != null
                ? downloads.settings() : OfflineDownloadSettings.get(this);
        int current = settings.maxParallel();
        View content = getLayoutInflater().inflate(R.layout.view_download_choice, null);
        ((TextView) content.findViewById(R.id.choice_title)).setText(R.string.downloads_parallel_title);
        LinearLayout list = content.findViewById(R.id.choice_list);
        BottomSheetDialog dialog = new BottomSheetDialog(this);
        for (int value = 1; value <= 5; value++) {
            View row = getLayoutInflater().inflate(R.layout.item_download_choice, list, false);
            ((TextView) row.findViewById(R.id.choice_text)).setText(String.valueOf(value));
            row.findViewById(R.id.choice_check).setVisibility(value == current ? View.VISIBLE : View.INVISIBLE);
            final int selected = value;
            row.setOnClickListener(view -> {
                if (downloads != null) downloads.setMaxParallelDownloads(selected);
                else OfflineDownloadSettings.get(this).setMaxParallel(selected);
                dialog.dismiss();
                refresh();
            });
            list.addView(row);
        }
        content.findViewById(R.id.choice_cancel).setOnClickListener(view -> dialog.dismiss());
        dialog.setContentView(content);
        dialog.show();
    }

    private void clearAll() {
        if (downloads == null) {
            Toast.makeText(this, R.string.downloads_load_error, Toast.LENGTH_SHORT).show();
            return;
        }
        reader.execute(() -> {
            List<String> ids = new ArrayList<>();
            Set<String> grouped = new HashSet<>();
            int items = 0;
            try {
                if (series != null) {
                    for (OfflineSeriesStore.Series group : series.list()) {
                        boolean counted = false;
                        for (OfflineSeriesStore.Episode episode : group.episodes()) {
                            ids.add(episode.id());
                            grouped.add(episode.id());
                            counted = true;
                        }
                        if (counted) items++;
                    }
                }
            } catch (RuntimeException ignored) {
                // Continue with the media3 records only.
            }
            try (androidx.media3.exoplayer.offline.DownloadCursor cursor =
                         downloads.manager().getDownloadIndex().getDownloads()) {
                while (cursor.moveToNext()) {
                    Download record = cursor.getDownload();
                    if (record.request == null) continue;
                    ids.add(record.request.id);
                    if (!grouped.contains(record.request.id)) items++;
                }
            } catch (RuntimeException | java.io.IOException ignored) {
                // Merging the index is best effort; the group ids remain actionable.
            }
            int count = items;
            main.post(() -> showClearDialog(ids, count));
        });
    }

    private void showClearDialog(List<String> ids, int items) {
        if (isFinishing() || ids.isEmpty()) return;
        OfflineDialogs.confirm(this, getString(R.string.downloads_confirm_title_clear),
                getString(R.string.downloads_clear_all_confirm, items),
                R.string.downloads_clear, () -> {
                    if (downloads != null) downloads.removeAll(ids);
                    finish();
                });
    }

    private void countItems() {
        if (downloads == null) {
            clearCount.setText(getString(R.string.downloads_clear_count, 0));
            return;
        }
        reader.execute(() -> {
            Set<String> grouped = new HashSet<>();
            int items = 0;
            try {
                if (series != null) {
                    for (OfflineSeriesStore.Series group : series.list()) {
                        boolean counted = false;
                        for (OfflineSeriesStore.Episode episode : group.episodes()) {
                            grouped.add(episode.id());
                            counted = true;
                        }
                        if (counted) items++;
                    }
                }
            } catch (RuntimeException ignored) {
                // Continue with the media3 records only.
            }
            try (androidx.media3.exoplayer.offline.DownloadCursor cursor =
                         downloads.manager().getDownloadIndex().getDownloads()) {
                while (cursor.moveToNext()) {
                    Download record = cursor.getDownload();
                    if (record.request != null && !grouped.contains(record.request.id)) items++;
                }
            } catch (RuntimeException | java.io.IOException ignored) {
                // Best effort count.
            }
            int count = items;
            main.post(() -> clearCount.setText(getString(R.string.downloads_clear_count, count)));
        });
    }
}
