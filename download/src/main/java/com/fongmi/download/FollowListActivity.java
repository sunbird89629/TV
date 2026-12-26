package com.fongmi.download;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.exoplayer.offline.DownloadCursor;
import androidx.media3.exoplayer.offline.DownloadManager;

import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** List of followed series with their check status and a check-all action. */
public final class FollowListActivity extends AppCompatActivity implements DownloadManager.Listener {

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final OfflineFollowStore.Listener followListener = this::reload;
    private final OfflineSeriesStore.Listener seriesListener = this::reload;
    private final OfflineSpeedMonitor.Listener speedListener = this::bindSpeed;

    private OfflineFollowStore followStore;
    private OfflineSeriesStore series;
    private OfflineDownloads downloads;
    private View back;
    private LinearLayout checkAll;
    private TextView checkAllText;
    private LinearLayout content;
    private ListView list;
    private TextView count;
    private TextView speedValue;
    private LinearLayout empty;
    private View emptyBrowse;
    private Adapter adapter;

    private List<OfflineFollowStore.Follow> follows = Collections.emptyList();
    private Map<String, Download> recordsById = Collections.emptyMap();
    private boolean visible;
    private boolean reading;
    private boolean refreshPending;
    private boolean checkingAll;

    public static void start(Context context) {
        context.startActivity(new Intent(context, FollowListActivity.class));
    }

    @Override
    protected void onCreate(@Nullable Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_follow_list);
        back = findViewById(R.id.follow_back);
        checkAll = findViewById(R.id.follow_check_all);
        checkAllText = findViewById(R.id.follow_check_all_text);
        content = findViewById(R.id.follow_content);
        list = findViewById(R.id.follow_list);
        count = findViewById(R.id.follow_count);
        speedValue = findViewById(R.id.speed_value);
        OfflineSpeedUi.bindTotal(speedValue, OfflineSpeedMonitor.emptySnapshot());
        empty = findViewById(R.id.follow_empty);
        emptyBrowse = findViewById(R.id.follow_empty_browse);
        adapter = new Adapter();
        list.setAdapter(adapter);
        back.setOnClickListener(view -> finish());
        checkAll.setOnClickListener(view -> checkAllNow());
        emptyBrowse.setOnClickListener(view -> returnHome());
        try {
            followStore = new OfflineFollowStore(this);
        } catch (RuntimeException ignored) {
            followStore = null;
        }
        try {
            series = new OfflineSeriesStore(this);
        } catch (RuntimeException ignored) {
            series = null;
        }
        try {
            downloads = OfflineDownloads.get(this);
        } catch (RuntimeException ignored) {
            downloads = null;
        }
        bindCheckAll();
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        refreshPending = false;
        if (followStore != null) followStore.addListener(followListener);
        if (series != null) series.addListener(seriesListener);
        if (downloads != null) downloads.manager().addListener(this);
        OfflineSpeedMonitor.get().addListener(downloads, speedListener);
        OfflineFollowScheduler.sync(this);
        reload();
        OfflineFollowChecker.runDue(getApplicationContext(), null);
    }

    @Override
    protected void onStop() {
        visible = false;
        if (followStore != null) followStore.removeListener(followListener);
        if (series != null) series.removeListener(seriesListener);
        if (downloads != null) downloads.manager().removeListener(this);
        OfflineSpeedMonitor.get().removeListener(speedListener);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        reader.shutdownNow();
        super.onDestroy();
    }

    private void bindSpeed(TransferSpeedSampler.Snapshot snapshot) {
        OfflineSpeedUi.bindTotal(speedValue, snapshot);
    }

    @Override
    public void onInitialized(DownloadManager manager) {
        reload();
    }

    @Override
    public void onDownloadChanged(DownloadManager manager, Download download, @Nullable Exception error) {
        reload();
    }

    @Override
    public void onDownloadRemoved(DownloadManager manager, Download download) {
        reload();
    }

    private void reload() {
        if (!visible) return;
        if (downloads == null) {
            render();
            return;
        }
        if (reading) {
            refreshPending = true;
            return;
        }
        reading = true;
        reader.execute(() -> {
            List<Download> loaded = new ArrayList<>();
            try (DownloadCursor cursor = downloads.manager().getDownloadIndex().getDownloads()) {
                while (cursor.moveToNext()) loaded.add(cursor.getDownload());
                main.post(() -> showRecords(loaded));
            } catch (IOException | RuntimeException error) {
                main.post(() -> showRecords(null));
            }
        });
    }

    private void showRecords(@Nullable List<Download> loaded) {
        reading = false;
        if (!visible) return;
        if (loaded == null) {
            recordsById = Collections.emptyMap();
        } else {
            Map<String, Download> byId = new HashMap<>();
            for (Download record : loaded) {
                if (record.request != null) byId.put(record.request.id, record);
            }
            recordsById = byId;
        }
        render();
        if (refreshPending) {
            refreshPending = false;
            reload();
        }
    }

    private void render() {
        if (adapter == null) return;
        List<OfflineFollowStore.Follow> current;
        try {
            current = followStore == null ? Collections.emptyList() : followStore.list();
        } catch (RuntimeException ignored) {
            current = Collections.emptyList();
        }
        follows = current;
        boolean isEmpty = current.isEmpty();
        content.setVisibility(isEmpty ? View.GONE : View.VISIBLE);
        empty.setVisibility(isEmpty ? View.VISIBLE : View.GONE);
        count.setText(getString(R.string.offline_follow_list_count, current.size()));
        adapter.submit(current);
        bindCheckAll();
    }

    private void bindCheckAll() {
        if (checkAll == null || checkAllText == null) return;
        checkAllText.setText(checkingAll
                ? R.string.offline_follow_list_checking_all : R.string.offline_follow_list_check_all);
        checkAll.setEnabled(!checkingAll);
        checkAll.setAlpha(checkingAll ? 0.5f : 1f);
    }

    private void checkAllNow() {
        if (checkingAll) return;
        if (follows.isEmpty()) {
            Toast.makeText(this, R.string.offline_follow_toast_checked_all_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        checkingAll = true;
        bindCheckAll();
        OfflineFollowChecker.checkAll(getApplicationContext(), outcomes -> {
            checkingAll = false;
            bindCheckAll();
            if (!isFinishing() && !isDestroyed()) {
                int message = outcomes.isEmpty()
                        ? R.string.offline_follow_toast_checked_all_empty
                        : R.string.offline_follow_toast_checked_all;
                Toast.makeText(this, outcomes.isEmpty() ? getString(message)
                        : getString(message, outcomes.size()), Toast.LENGTH_SHORT).show();
            }
            reload();
        });
    }

    private void returnHome() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(launch);
        }
        finish();
    }

    private final class Adapter extends BaseAdapter {

        private final LayoutInflater inflater = LayoutInflater.from(FollowListActivity.this);
        private List<OfflineFollowStore.Follow> items = Collections.emptyList();

        void submit(List<OfflineFollowStore.Follow> values) {
            items = values == null ? Collections.emptyList() : List.copyOf(values);
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Nullable
        @Override
        public OfflineFollowStore.Follow getItem(int position) {
            return position >= 0 && position < items.size() ? items.get(position) : null;
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, @Nullable View recycled, ViewGroup parent) {
            View row = recycled == null ? inflater.inflate(R.layout.item_follow_row, parent, false) : recycled;
            OfflineFollowStore.Follow follow = getItem(position);
            if (follow == null) return row;
            TextView title = row.findViewById(R.id.follow_row_title);
            TextView tag = row.findViewById(R.id.follow_row_tag);
            TextView statusView = row.findViewById(R.id.follow_row_status);
            TextView metaView = row.findViewById(R.id.follow_row_meta);
            LinearProgressIndicator progress = row.findViewById(R.id.follow_row_progress);

            long now = System.currentTimeMillis();
            OfflineFollowRules.Status status = OfflineFollowUi.status(FollowListActivity.this,
                    follow, recordsById, series);
            title.setText(OfflineFollowUi.displayTitle(FollowListActivity.this, follow.title()));
            tag.setVisibility(status.newTag() ? View.VISIBLE : View.GONE);
            statusView.setText(OfflineFollowUi.rowStatus(FollowListActivity.this, follow, status));
            statusView.setTextColor(ContextCompat.getColor(FollowListActivity.this,
                    OfflineFollowUi.isFailure(status) ? R.color.offline_red : R.color.offline_secondary));
            metaView.setText(OfflineFollowUi.rowMeta(FollowListActivity.this, follow, now));
            boolean downloading = status.kind() == OfflineFollowRules.Kind.DOWNLOADING;
            progress.setVisibility(downloading ? View.VISIBLE : View.GONE);
            if (downloading) progress.setProgressCompat(status.percent(), false);
            row.setOnClickListener(view -> FollowManageDialog.show(FollowListActivity.this,
                    follow.id(), FollowListActivity.this::reload));
            return row;
        }
    }
}
