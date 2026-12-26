package com.fongmi.download;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.media3.common.C;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.exoplayer.offline.DownloadManager;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.io.IOException;
import java.text.NumberFormat;
import java.util.Collections;

/** One standalone download record: progress, pause/resume, play and delete. */
public final class VideoDetailActivity extends AppCompatActivity implements DownloadManager.Listener {

    private static final String EXTRA_ID = "download_id";
    static final String ACTION_OPEN_VIDEO_DETAIL = "com.fongmi.download.action.OPEN_VIDEO_DETAIL";

    private OfflineDownloads downloads;
    private String downloadId;
    private TextView titleView;
    private TextView metaView;
    private TextView sizeView;
    private TextView watchView;
    private TextView infoSize;
    private TextView infoStatus;
    private LinearProgressIndicator progress;
    private MaterialButton actionButton;
    private MaterialButton deleteButton;
    private boolean visible;
    private final SharedPreferences.OnSharedPreferenceChangeListener watchListener = (preferences, id) -> {
        if (id != null && id.equals(downloadId)) refresh();
    };
    private final OfflineSpeedMonitor.Listener speedListener = this::bindSpeed;
    private TextView speedValue;

    public static void start(Context context, String id) {
        context.startActivity(createIntent(context, id));
    }

    static Intent createIntent(Context context, String id) {
        return new Intent(context, VideoDetailActivity.class)
                .putExtra(EXTRA_ID, id);
    }

    static Intent notificationIntent(Context context, String id) {
        return createIntent(context, id)
                .setAction(ACTION_OPEN_VIDEO_DETAIL)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        downloadId = getIntent().getStringExtra(EXTRA_ID);
        if (downloadId == null) {
            finish();
            return;
        }
        setContentView(R.layout.activity_video_detail);
        findViewById(R.id.video_back).setOnClickListener(view -> finish());
        titleView = findViewById(R.id.video_title);
        metaView = findViewById(R.id.video_meta);
        sizeView = findViewById(R.id.video_size);
        watchView = findViewById(R.id.video_watch);
        infoSize = findViewById(R.id.video_info_size);
        infoStatus = findViewById(R.id.video_info_status);
        progress = findViewById(R.id.video_progress);
        actionButton = findViewById(R.id.video_pause);
        deleteButton = findViewById(R.id.video_delete);
        speedValue = findViewById(R.id.speed_value);
        OfflineSpeedUi.bindTotal(speedValue, OfflineSpeedMonitor.emptySnapshot());
        try {
            downloads = OfflineDownloads.get(this);
        } catch (RuntimeException ignored) {
            downloads = null;
        }
        actionButton.setOnClickListener(view -> onAction());
        deleteButton.setOnClickListener(view -> confirmDelete());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) return;
        setIntent(intent);
        String requested = intent.getStringExtra(EXTRA_ID);
        if (requested == null || requested.trim().isEmpty()) return;
        requested = requested.trim();
        if (!requested.equals(downloadId)) {
            downloadId = requested;
            if (visible) refresh();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        if (downloads != null) {
            downloads.manager().addListener(this);
            downloads.watchHistory().addListener(watchListener);
        }
        OfflineSpeedMonitor.get().addListener(downloads, speedListener);
        refresh();
    }

    @Override
    protected void onStop() {
        visible = false;
        OfflineSpeedMonitor.get().removeListener(speedListener);
        if (downloads != null) {
            downloads.manager().removeListener(this);
            downloads.watchHistory().removeListener(watchListener);
        }
        super.onStop();
    }

    private void bindSpeed(TransferSpeedSampler.Snapshot snapshot) {
        OfflineSpeedUi.bindTotal(speedValue, snapshot);
    }

    @Override
    public void onInitialized(DownloadManager manager) {
        refresh();
    }

    @Override
    public void onDownloadChanged(DownloadManager manager, Download download, Exception error) {
        refresh();
    }

    @Override
    public void onDownloadRemoved(DownloadManager manager, Download download) {
        if (download.request != null && download.request.id.equals(downloadId)) finish();
    }

    private void refresh() {
        if (!visible) return;
        Download record = loadRecord();
        if (record == null) {
            finish();
            return;
        }
        bind(record);
    }

    @Nullable
    private Download loadRecord() {
        if (downloads == null) return null;
        try {
            return downloads.manager().getDownloadIndex().getDownload(downloadId);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private void bind(Download record) {
        CharSequence title = downloads == null ? record.request.id : downloads.title(record.request);
        titleView.setText(title);
        CharSequence percent = percentText(record);
        CharSequence state = stateLabel(record);
        metaView.setText(percent == null ? state : getString(R.string.downloads_progress, state, percent));
        CharSequence size = sizeText(record);
        sizeView.setText(size == null ? "" : size);
        infoSize.setText(size == null ? "" : size);
        infoStatus.setText(state);
        OfflineWatchHistory.Progress watched = record.state == Download.STATE_COMPLETED && downloads != null
                ? downloads.watchHistory().get(record.request.id) : null;
        watchView.setVisibility(watched == null ? View.GONE : View.VISIBLE);
        watchView.setText(watched == null ? null : watched.label(this));

        float value = record.getPercentDownloaded();
        boolean known = value != C.PERCENTAGE_UNSET;
        progress.setVisibility(known ? View.VISIBLE : View.GONE);
        progress.setProgressCompat(known ? Math.round(value) : 0, false);

        switch (record.state) {
            case Download.STATE_COMPLETED -> {
                actionButton.setVisibility(View.VISIBLE);
                actionButton.setText(watched == null ? R.string.downloads_video_play : watched.playLabel());
                actionButton.setEnabled(true);
            }
            case Download.STATE_STOPPED -> {
                actionButton.setVisibility(View.VISIBLE);
                actionButton.setText(R.string.downloads_video_resume);
                actionButton.setEnabled(true);
            }
            case Download.STATE_FAILED -> {
                actionButton.setVisibility(View.VISIBLE);
                actionButton.setText(R.string.downloads_action_retry);
                actionButton.setEnabled(true);
            }
            case Download.STATE_REMOVING, Download.STATE_RESTARTING -> {
                actionButton.setVisibility(View.VISIBLE);
                actionButton.setText(R.string.downloads_video_pause);
                actionButton.setEnabled(false);
            }
            default -> {
                actionButton.setVisibility(View.VISIBLE);
                actionButton.setText(R.string.downloads_video_pause);
                actionButton.setEnabled(true);
            }
        }
    }

    private void onAction() {
        Download record = loadRecord();
        if (record == null || downloads == null) return;
        switch (record.state) {
            case Download.STATE_COMPLETED -> OfflinePlayerActivity.start(this, downloadId);
            case Download.STATE_STOPPED -> downloads.resume(downloadId);
            case Download.STATE_FAILED -> OfflineSeriesDownloads.retry(this, downloadId,
                    Collections.singletonList(downloadId));
            default -> downloads.pause(downloadId);
        }
    }

    private void confirmDelete() {
        Download record = loadRecord();
        if (record == null || downloads == null) return;
        CharSequence title = downloads.title(record.request);
        OfflineDialogs.confirm(this, getString(R.string.downloads_confirm_title_remove),
                getString(R.string.downloads_confirm_remove, title),
                R.string.downloads_action_remove, () -> {
                    downloads.remove(downloadId);
                    finish();
                });
    }

    private CharSequence stateLabel(Download record) {
        return getString(switch (record.state) {
            case Download.STATE_COMPLETED -> R.string.downloads_completed;
            case Download.STATE_STOPPED -> R.string.downloads_paused;
            case Download.STATE_FAILED -> R.string.downloads_failed;
            case Download.STATE_REMOVING -> R.string.downloads_removing;
            case Download.STATE_RESTARTING -> R.string.series_state_preparing;
            case Download.STATE_DOWNLOADING -> R.string.downloads_active;
            default -> downloads != null && downloads.manager().isWaitingForRequirements()
                    ? R.string.downloads_waiting_network : R.string.downloads_waiting;
        });
    }

    @Nullable
    private CharSequence percentText(Download record) {
        float percent = record.getPercentDownloaded();
        if (percent == C.PERCENTAGE_UNSET) return null;
        return NumberFormat.getPercentInstance().format(percent / 100d);
    }

    @Nullable
    private CharSequence sizeText(Download record) {
        long downloaded = record.getBytesDownloaded();
        long total = record.contentLength;
        if (downloaded <= 0 && total <= 0) return null;
        if (record.state == Download.STATE_COMPLETED) {
            return Formatter.formatShortFileSize(this, downloaded > 0 ? downloaded : total);
        }
        if (total > 0) {
            return getString(R.string.downloads_size_progress,
                    Formatter.formatShortFileSize(this, Math.max(0, downloaded)),
                    Formatter.formatShortFileSize(this, total));
        }
        return Formatter.formatShortFileSize(this, downloaded);
    }
}
