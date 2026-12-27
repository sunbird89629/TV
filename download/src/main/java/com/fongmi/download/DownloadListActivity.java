package com.fongmi.download;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.media3.common.C;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.exoplayer.offline.DownloadCursor;
import androidx.media3.exoplayer.offline.DownloadManager;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.io.IOException;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Downloads centre: one flat row per series or single video, split into unfinished and completed
 * sections. Episodes live in {@link SeriesEpisodesActivity}; single records open their own detail
 * page. The top bar keeps the aggregate transfer speed and settings, storage sits under the follow
 * entry, and the task heading holds the queue counts with the global pause/resume on its right.
 */
public final class DownloadListActivity extends AppCompatActivity implements DownloadManager.Listener {

    static final String ACTION_OPEN_DOWNLOAD_CENTER = "com.fongmi.download.action.OPEN_DOWNLOAD_CENTER";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final Runnable ticker = this::tick;
    private final OfflineSeriesStore.Listener seriesListener = this::reload;
    private final OfflineSpeedMonitor.Listener speedListener = this::bindSpeed;

    private final Runnable artworkListener = () -> {
        if (this.adapter != null) this.adapter.notifyDataSetChanged();
    };

    private OfflineDownloads downloads;
    private OfflineSeriesStore series;
    private OfflineFollowStore followStore;
    private ListView list;
    private View empty;
    private TextView storageUsage;
    private TextView speedValue;
    private TextView followSummary;
    private View taskHeading;
    private TextView taskCounts;
    private LinearProgressIndicator storageProgress;
    private MaterialButton pauseAll;
    private RowAdapter adapter;
    private Set<String> followedGroups = Collections.emptySet();
    private final OfflineFollowStore.Listener followListener = this::reload;
    private final SharedPreferences.OnSharedPreferenceChangeListener watchListener = (preferences, id) -> {
        if (this.visible && this.adapter != null) this.adapter.notifyDataSetChanged();
    };

    private List<Download> records = Collections.emptyList();
    private Map<String, Download> recordsById = Collections.emptyMap();
    private boolean visible;
    private boolean reading;
    private boolean refreshPending;
    private boolean resumeMode;

    public static void start(Context context) {
        context.startActivity(createIntent(context));
    }

    static Intent createIntent(Context context) {
        return new Intent(context, DownloadListActivity.class);
    }

    static Intent notificationIntent(Context context) {
        return createIntent(context)
                .setAction(ACTION_OPEN_DOWNLOAD_CENTER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_download_list);
        findViewById(R.id.download_back).setOnClickListener(view -> finish());
        findViewById(R.id.download_settings).setOnClickListener(view -> DownloadSettingsActivity.start(this));
        findViewById(R.id.download_browse).setOnClickListener(view -> finish());
        findViewById(R.id.follow_entry).setOnClickListener(view -> FollowListActivity.start(this));
        storageUsage = findViewById(R.id.storage_usage);
        storageProgress = findViewById(R.id.storage_progress);
        speedValue = findViewById(R.id.speed_value);
        OfflineSpeedUi.bindTotal(speedValue, OfflineSpeedMonitor.emptySnapshot());
        followSummary = findViewById(R.id.follow_entry_summary);
        taskHeading = findViewById(R.id.task_heading);
        taskCounts = findViewById(R.id.task_heading_counts);
        pauseAll = findViewById(R.id.global_pause);
        list = findViewById(R.id.download_list);
        empty = findViewById(R.id.download_empty);
        adapter = new RowAdapter();
        list.setAdapter(adapter);
        list.setEmptyView(empty);
        list.setOnItemClickListener((parent, view, position, id) -> open(adapter.getItem(position)));
        pauseAll.setOnClickListener(view -> {
            if (resumeMode) resumeAll();
            else pauseAll();
        });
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
        try {
            followStore = new OfflineFollowStore(this);
        } catch (RuntimeException ignored) {
            followStore = null;
        }
        updateStorage();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (visible) reload();
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        refreshPending = false;
        if (series != null) series.addListener(seriesListener);
        OfflineArtwork.get(this).addListener(artworkListener);
        if (followStore != null) followStore.addListener(followListener);
        OfflineSpeedMonitor.get().addListener(downloads, speedListener);
        OfflineFollowScheduler.sync(this);
        if (downloads != null) {
            downloads.manager().addListener(this);
            downloads.watchHistory().addListener(watchListener);
            reload();
        } else {
            renderRows();
        }
        OfflineFollowChecker.runDue(getApplicationContext(), null);
        tick();
    }

    @Override
    protected void onStop() {
        visible = false;
        main.removeCallbacks(ticker);
        OfflineSpeedMonitor.get().removeListener(speedListener);
        if (downloads != null) {
            downloads.manager().removeListener(this);
            downloads.watchHistory().removeListener(watchListener);
        }
        if (series != null) series.removeListener(seriesListener);
        OfflineArtwork.get(this).removeListener(artworkListener);
        if (followStore != null) followStore.removeListener(followListener);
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

    private void reload() {
        if (!visible) return;
        if (downloads == null) {
            renderRows();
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
            records = Collections.emptyList();
            recordsById = Collections.emptyMap();
            Toast.makeText(this, R.string.downloads_load_error, Toast.LENGTH_SHORT).show();
        } else {
            loaded.sort((first, second) -> Long.compare(second.startTimeMs, first.startTimeMs));
            records = Collections.unmodifiableList(loaded);
            Map<String, Download> byId = new HashMap<>();
            for (Download record : records) {
                if (record.request != null) byId.put(record.request.id, record);
            }
            recordsById = Collections.unmodifiableMap(byId);
        }
        renderRows();
        if (refreshPending) {
            refreshPending = false;
            reload();
        }
    }

    private void renderRows() {
        if (adapter == null) return;
        Set<String> followed = new HashSet<>();
        try {
            if (followStore != null) {
                for (OfflineFollowStore.Follow follow : followStore.list()) followed.add(follow.id());
            }
        } catch (RuntimeException ignored) {
            // Treat as not following anything.
        }
        followedGroups = followed;
        List<OfflineSeriesStore.Series> groups;
        try {
            groups = series == null ? Collections.emptyList() : series.list();
        } catch (RuntimeException ignored) {
            groups = Collections.emptyList();
        }
        Set<String> groupedIds = new HashSet<>();
        List<GroupRow> groupRows = new ArrayList<>(groups.size());
        for (OfflineSeriesStore.Series group : groups) {
            List<OfflineSeriesStore.Episode> visible = visibleEpisodes(group);
            if (visible.isEmpty()) continue;
            GroupStats stats = stats(group, visible);
            if (stats.total == 0) continue;
            for (OfflineSeriesStore.Episode episode : visible) groupedIds.add(episode.id());
            groupRows.add(new GroupRow(group, stats));
        }

        List<CardRow> pending = new ArrayList<>();
        List<CardRow> finished = new ArrayList<>();
        for (GroupRow row : groupRows) {
            (row.stats().hasWork() ? pending : finished).add(row);
        }
        for (Download record : records) {
            if (record.request == null || groupedIds.contains(record.request.id)
                    || (downloads != null && downloads.isRemoved(record.request.id))) continue;
            CardRow row = new RecordRow(record);
            if (record.state == Download.STATE_COMPLETED) finished.add(row);
            else pending.add(row);
        }
        Comparator<CardRow> newestFirst = Comparator.comparingLong(CardRow::submittedAt).reversed();
        pending.sort(newestFirst);
        finished.sort(newestFirst);
        applyDuplicateHints(pending, finished);

        int active = 0;
        int waiting = 0;
        int paused = 0;
        for (CardRow row : pending) {
            if (row instanceof GroupRow group) {
                GroupStats stats = group.stats();
                if (stats.groupPaused) paused++;
                else if (stats.active > 0) active++;
                else if (stats.preparing || stats.restarting > 0 || stats.queued > 0
                        || stats.restorable > 0 || stats.failed > 0) waiting++;
                else if (stats.paused > 0) paused++;
                else waiting++;
            } else if (row instanceof RecordRow record) {
                switch (record.record().state) {
                    case Download.STATE_DOWNLOADING -> active++;
                    case Download.STATE_STOPPED -> paused++;
                    default -> waiting++;
                }
            }
        }

        List<Row> rows = new ArrayList<>();
        if (!pending.isEmpty() || !finished.isEmpty()) {
            rows.addAll(pending);
            if (!finished.isEmpty()) {
                rows.add(new HeaderRow(getString(R.string.downloads_section_completed), null));
                rows.addAll(finished);
            }
        }
        adapter.submit(rows);
        renderFollowSummary();
        if (taskCounts != null) {
            taskCounts.setText(getString(R.string.downloads_queue_summary, active, waiting, paused));
        }
        if (taskHeading != null) {
            taskHeading.setVisibility(rows.isEmpty() ? View.GONE : View.VISIBLE);
        }

        resumeMode = active == 0 && paused > 0;
        if (active == 0 && paused == 0) {
            pauseAll.setVisibility(View.GONE);
        } else {
            pauseAll.setVisibility(View.VISIBLE);
            pauseAll.setText(resumeMode ? R.string.downloads_resume_all : R.string.downloads_pause_all);
        }
    }

    private void applyDuplicateHints(List<CardRow> pending, List<CardRow> finished) {
        List<CardRow> rows = new ArrayList<>(pending.size() + finished.size());
        rows.addAll(pending);
        rows.addAll(finished);
        List<String> titles = new ArrayList<>(rows.size());
        List<String> details = new ArrayList<>(rows.size());
        for (CardRow row : rows) {
            titles.add(cardTitle(row));
            details.add(cardDetail(row));
        }
        DownloadCenterLabels.Hint[] hints = DownloadCenterLabels.hints(titles, details);
        for (int i = 0; i < rows.size(); i++) {
            DownloadCenterLabels.Hint hint = hints[i];
            String text = null;
            if (hint != null) {
                text = hint.isFallback()
                        ? getString(R.string.downloads_duplicate_fallback, hint.ordinal())
                        : hint.metadata();
            }
            rows.get(i).setDuplicateHint(text);
        }
    }

    private String cardTitle(CardRow row) {
        if (row instanceof GroupRow group) {
            String name = group.series().title();
            return name == null || name.trim().isEmpty()
                    ? getString(R.string.series_default_title) : name;
        }
        if (row instanceof RecordRow record) {
            Download value = record.record();
            return downloads == null || value.request == null
                    ? (value.request == null ? "" : value.request.id) : downloads.title(value.request);
        }
        return "";
    }

    private String cardDetail(CardRow row) {
        if (!(row instanceof GroupRow group)) return "";
        String line = clean(group.series().line());
        String quality = clean(group.series().quality());
        if (line.isEmpty()) return quality;
        if (quality.isEmpty() || line.equals(quality)) return line;
        return getString(R.string.downloads_progress, line, quality);
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    private void renderFollowSummary() {
        if (followSummary == null) return;
        List<OfflineFollowStore.Follow> follows;
        try {
            follows = followStore == null ? Collections.emptyList() : followStore.list();
        } catch (RuntimeException ignored) {
            follows = Collections.emptyList();
        }
        if (follows.isEmpty()) {
            followSummary.setText(R.string.offline_follow_entry_summary_empty);
            return;
        }
        int withNew = 0;
        for (OfflineFollowStore.Follow follow : follows) {
            OfflineFollowRules.Status status = OfflineFollowUi.status(this, follow, recordsById, series);
            if (status.kind() == OfflineFollowRules.Kind.DOWNLOADING) withNew++;
        }
        followSummary.setText(withNew > 0
                ? getString(R.string.offline_follow_entry_summary, follows.size(), withNew)
                : getString(R.string.offline_follow_entry_summary_latest, follows.size()));
    }

    private void open(Row row) {
        if (row instanceof GroupRow group) {
            SeriesEpisodesActivity.start(this, group.series().id());
        } else if (row instanceof RecordRow item) {
            Download record = currentRecord(item.record());
            if (record == null) return;
            VideoDetailActivity.start(this, record.request.id);
        }
    }

    private void pauseAll() {
        Set<String> grouped = new HashSet<>();
        for (OfflineSeriesStore.Series group : groupsSnapshot()) {
            List<String> ids = allGroupIds(group);
            if (ids.isEmpty()) continue;
            grouped.addAll(ids);
            if (allCompleted(group)) continue;
            OfflineSeriesDownloads.pause(this, group.id(), ids);
        }
        if (downloads != null) {
            for (Download record : records) {
                if (record.request == null || grouped.contains(record.request.id)) continue;
                if (record.state == Download.STATE_COMPLETED || record.state == Download.STATE_FAILED
                        || record.state == Download.STATE_REMOVING) continue;
                downloads.pause(record.request.id);
            }
        }
        renderRows();
    }

    private void resumeAll() {
        Set<String> grouped = new HashSet<>();
        for (OfflineSeriesStore.Series group : groupsSnapshot()) {
            List<String> ids = allGroupIds(group);
            if (ids.isEmpty()) continue;
            grouped.addAll(ids);
            if (OfflineSeriesDownloads.isPaused(this, group.id())) {
                OfflineSeriesDownloads.resume(this, group.id(), ids);
            }
        }
        if (downloads != null) {
            for (Download record : records) {
                if (record.request == null || grouped.contains(record.request.id)) continue;
                if (record.state == Download.STATE_STOPPED) downloads.resume(record.request.id);
            }
        }
        renderRows();
    }

    private List<OfflineSeriesStore.Series> groupsSnapshot() {
        try {
            return series == null ? Collections.emptyList() : series.list();
        } catch (RuntimeException ignored) {
            return Collections.emptyList();
        }
    }

    private List<String> allGroupIds(OfflineSeriesStore.Series group) {
        List<String> ids = new ArrayList<>(group.episodes().size());
        for (OfflineSeriesStore.Episode episode : group.episodes()) ids.add(episode.id());
        return ids;
    }

    private boolean allCompleted(OfflineSeriesStore.Series group) {
        boolean any = false;
        for (OfflineSeriesStore.Episode episode : group.episodes()) {
            if (removed(group.id(), episode.id())) continue;
            any = true;
            Download record = recordsById.get(episode.id());
            if (record == null || record.state != Download.STATE_COMPLETED) return false;
        }
        return any;
    }

    private boolean canPlay(String id) {
        Download record = recordsById.get(id);
        return record != null && record.state == Download.STATE_COMPLETED
                && downloads != null && !downloads.isRemoved(id);
    }

    private List<OfflineSeriesStore.Episode> visibleEpisodes(OfflineSeriesStore.Series group) {
        List<OfflineSeriesStore.Episode> episodes = new ArrayList<>(group.episodes().size());
        for (OfflineSeriesStore.Episode episode : group.episodes()) {
            if (!removed(group.id(), episode.id())) episodes.add(episode);
        }
        return episodes;
    }

    private boolean removed(String groupId, String episodeId) {
        try {
            if (downloads != null) return downloads.isRemoved(episodeId);
            return series != null && series.isRemoved(groupId, episodeId);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private GroupStats stats(OfflineSeriesStore.Series group, List<OfflineSeriesStore.Episode> episodes) {
        int completed = 0;
        int active = 0;
        int queued = 0;
        int paused = 0;
        int failed = 0;
        int restorable = 0;
        int restarting = 0;
        boolean groupPaused = group.paused();
        for (OfflineSeriesStore.Episode episode : episodes) {
            Download record = recordsById.get(episode.id());
            if (record == null) {
                switch (episode.state()) {
                    case FAILED -> failed++;
                    case SKIPPED -> {
                    }
                    case PENDING -> {
                        if (groupPaused) paused++;
                        else restorable++;
                    }
                    default -> {
                    }
                }
                continue;
            }
            switch (record.state) {
                case Download.STATE_COMPLETED -> completed++;
                case Download.STATE_DOWNLOADING -> active++;
                case Download.STATE_STOPPED -> paused++;
                case Download.STATE_FAILED -> failed++;
                case Download.STATE_RESTARTING -> restarting++;
                default -> queued++;
            }
        }
        boolean preparing = OfflineSeriesDownloads.isPreparing(group.id());
        return new GroupStats(episodes.size(), completed, active, queued, paused, failed,
                restorable, restarting, groupPaused, preparing);
    }

    private int groupStatus(GroupStats stats) {
        if (stats.groupPaused) return R.string.downloads_paused;
        if (stats.active > 0) return R.string.downloads_active;
        if (stats.preparing || stats.restarting > 0 || stats.queued > 0 || stats.restorable > 0) {
            return R.string.downloads_waiting;
        }
        if (stats.failed > 0) return R.string.downloads_failed;
        if (stats.completed >= stats.total) return R.string.downloads_completed;
        return R.string.downloads_paused;
    }

    private CharSequence recordMeta(Download record) {
        StringBuilder meta = new StringBuilder(stateLabel(record));
        CharSequence percent = percentText(record);
        if (record.state != Download.STATE_COMPLETED && percent != null) {
            meta.append(" · ").append(percent);
        }
        CharSequence size = sizeText(record);
        if (size != null && size.length() > 0) meta.append(" · ").append(size);
        return meta;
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

    private Download currentRecord(Download record) {
        if (downloads == null || record == null) return record;
        for (Download current : downloads.manager().getCurrentDownloads()) {
            if (current.request.id.equals(record.request.id)) return current;
        }
        return record;
    }

    private void bindSpeed(TransferSpeedSampler.Snapshot snapshot) {
        OfflineSpeedUi.bindTotal(speedValue, snapshot);
    }

    private void tick() {
        if (!visible) return;
        updateStorage();
        main.postDelayed(ticker, 1000);
    }

    private void updateStorage() {
        try {
            StatFs stat = new StatFs(getFilesDir().getAbsolutePath());
            long total = stat.getTotalBytes();
            long available = stat.getAvailableBytes();
            long used = Math.max(0, total - available);
            storageUsage.setText(getString(R.string.downloads_storage_usage,
                    Formatter.formatShortFileSize(this, used),
                    Formatter.formatShortFileSize(this, total)));
            storageProgress.setProgressCompat(total > 0 ? Math.round(used * 100f / total) : 0, false);
        } catch (RuntimeException ignored) {
            storageUsage.setText("");
            storageProgress.setProgressCompat(0, false);
        }
    }

    private abstract static class Row {
    }

    private static final class HeaderRow extends Row {
        private final String title;
        @Nullable
        private final String info;

        private HeaderRow(String title, @Nullable String info) {
            this.title = title;
            this.info = info;
        }
    }

    private abstract static class CardRow extends Row {
        @Nullable
        private String duplicateHint;

        abstract long submittedAt();

        @Nullable
        private String duplicateHint() {
            return duplicateHint;
        }

        private void setDuplicateHint(@Nullable String duplicateHint) {
            this.duplicateHint = duplicateHint;
        }
    }

    private static final class GroupRow extends CardRow {
        private final OfflineSeriesStore.Series series;
        private final GroupStats stats;

        private GroupRow(OfflineSeriesStore.Series series, GroupStats stats) {
            this.series = series;
            this.stats = stats;
        }

        private OfflineSeriesStore.Series series() {
            return series;
        }

        private GroupStats stats() {
            return stats;
        }

        @Override
        long submittedAt() {
            return series.submittedAt();
        }
    }

    private static final class RecordRow extends CardRow {
        private final Download record;

        private RecordRow(Download record) {
            this.record = record;
        }

        private Download record() {
            return record;
        }

        @Override
        long submittedAt() {
            return record.startTimeMs;
        }
    }

    private static final class GroupStats {
        private final int total;
        private final int completed;
        private final int active;
        private final int queued;
        private final int paused;
        private final int failed;
        private final int restorable;
        private final int restarting;
        private final boolean groupPaused;
        private final boolean preparing;

        private GroupStats(int total, int completed, int active, int queued, int paused, int failed,
                           int restorable, int restarting, boolean groupPaused, boolean preparing) {
            this.total = total;
            this.completed = completed;
            this.active = active;
            this.queued = queued;
            this.paused = paused;
            this.failed = failed;
            this.restorable = restorable;
            this.restarting = restarting;
            this.groupPaused = groupPaused;
            this.preparing = preparing;
        }

        private boolean hasWork() {
            return completed < total;
        }
    }

    private final class RowAdapter extends BaseAdapter {

        private static final int TYPE_HEADER = 0;
        private static final int TYPE_CARD = 1;

        private final LayoutInflater inflater = LayoutInflater.from(DownloadListActivity.this);
        private List<Row> rows = Collections.emptyList();

        private void submit(List<Row> rows) {
            this.rows = rows == null ? Collections.emptyList() : List.copyOf(rows);
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Row getItem(int position) {
            return position >= 0 && position < rows.size() ? rows.get(position) : null;
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getViewTypeCount() {
            return 2;
        }

        @Override
        public int getItemViewType(int position) {
            return getItem(position) instanceof HeaderRow ? TYPE_HEADER : TYPE_CARD;
        }

        @Override
        public View getView(int position, View recycled, ViewGroup parent) {
            Row item = getItem(position);
            if (item instanceof HeaderRow header) {
                View row = recycled == null
                        ? inflater.inflate(R.layout.item_download_center_header, parent, false) : recycled;
                TextView title = row.findViewById(R.id.header_title);
                TextView info = row.findViewById(R.id.header_info);
                title.setText(header.title);
                if (header.info == null || header.info.isEmpty()) {
                    info.setText("");
                    info.setVisibility(View.GONE);
                } else {
                    info.setVisibility(View.VISIBLE);
                    info.setText(header.info);
                }
                return row;
            }
            View row = recycled == null
                    ? inflater.inflate(R.layout.item_download_center_row, parent, false) : recycled;
            if (item instanceof GroupRow group) return bindGroup(row, group);
            if (item instanceof RecordRow record) return bindRecord(row, record);
            return row;
        }

        private View bindGroup(View row, GroupRow item) {
            OfflineSeriesStore.Series group = item.series();
            OfflineArtwork.get(DownloadListActivity.this).bind(row.findViewById(R.id.row_cover),
                    series == null ? null : series.artworkKey(group.id()));
            GroupStats stats = item.stats();
            TextView title = row.findViewById(R.id.row_title);
            TextView meta = row.findViewById(R.id.row_meta);
            TextView warning = row.findViewById(R.id.row_warning);
            LinearProgressIndicator progress = row.findViewById(R.id.row_progress);

            title.setText(cardTitle(item));
            boolean followed = followedGroups.contains(group.id());
            if (row.findViewById(R.id.row_tag) != null) {
                row.findViewById(R.id.row_tag).setVisibility(followed ? View.VISIBLE : View.GONE);
            }
            bindDuplicateHint(row, item);
            int percent = stats.total > 0 ? Math.round(stats.completed * 100f / stats.total) : 0;
            int statusRes = groupStatus(stats);
            if (followed && stats.hasWork() && !stats.groupPaused && statusRes != R.string.downloads_failed) {
                statusRes = R.string.offline_follow_auto_download_status;
            }
            meta.setText(getString(R.string.downloads_progress,
                    getString(statusRes),
                    getString(R.string.downloads_episode_progress, stats.completed, stats.total, percent)));
            if (stats.failed > 0) {
                warning.setVisibility(View.VISIBLE);
                warning.setText(getString(R.string.downloads_failed_hint, stats.failed));
            } else {
                warning.setVisibility(View.GONE);
            }
            boolean complete = stats.completed >= stats.total;
            progress.setVisibility(complete ? View.GONE : View.VISIBLE);
            progress.setProgressCompat(percent, false);
            progress.setIndicatorColor(ContextCompat.getColor(DownloadListActivity.this,
                    stats.groupPaused ? R.color.offline_secondary : R.color.offline_red));
            String playId = null;
            CharSequence watchText = null;
            OfflineWatchHistory.Progress watched = null;
            if (complete && downloads != null) {
                List<OfflineSeriesStore.Episode> episodes = visibleEpisodes(group);
                OfflineWatchHistory.EpisodeProgress latest = downloads.watchHistory()
                        .latestEpisode(episodes, DownloadListActivity.this::canPlay, false);
                if (latest != null) {
                    playId = latest.episode().id();
                    watched = latest.progress();
                    watchText = getString(R.string.downloads_progress,
                            OfflineEpisodeOrder.episodeName(group, latest.episode()),
                            watched.label(DownloadListActivity.this));
                } else {
                    for (OfflineSeriesStore.Episode episode : OfflineEpisodeOrder.order(group.title(), episodes)) {
                        if (!canPlay(episode.id())) continue;
                        playId = episode.id();
                        break;
                    }
                }
            }
            bindWatch(row, playId, watched, watchText);
            row.setOnClickListener(view -> SeriesEpisodesActivity.start(DownloadListActivity.this, group.id()));
            return row;
        }

        private View bindRecord(View row, RecordRow item) {
            OfflineArtwork.get(DownloadListActivity.this).bind(row.findViewById(R.id.row_cover), null);
            Download record = currentRecord(item.record());
            TextView title = row.findViewById(R.id.row_title);
            TextView meta = row.findViewById(R.id.row_meta);
            TextView warning = row.findViewById(R.id.row_warning);
            LinearProgressIndicator progress = row.findViewById(R.id.row_progress);

            title.setText(cardTitle(item));
            bindDuplicateHint(row, item);
            meta.setText(recordMeta(record));
            warning.setVisibility(View.GONE);
            boolean complete = record.state == Download.STATE_COMPLETED;
            float percent = record.getPercentDownloaded();
            boolean showProgress = !complete && percent != C.PERCENTAGE_UNSET;
            progress.setVisibility(showProgress ? View.VISIBLE : View.GONE);
            if (showProgress) progress.setProgressCompat(Math.round(percent), false);
            progress.setIndicatorColor(ContextCompat.getColor(DownloadListActivity.this,
                    record.state == Download.STATE_STOPPED ? R.color.offline_secondary : R.color.offline_red));
            String playId = complete && canPlay(record.request.id) ? record.request.id : null;
            OfflineWatchHistory.Progress watched = playId == null ? null : downloads.watchHistory().get(playId);
            bindWatch(row, playId, watched, watched == null ? null : watched.label(DownloadListActivity.this));
            row.setOnClickListener(view -> VideoDetailActivity.start(DownloadListActivity.this, record.request.id));
            return row;
        }

        private void bindDuplicateHint(View row, CardRow item) {
            TextView diff = row.findViewById(R.id.row_diff);
            String hint = item.duplicateHint();
            if (diff != null) {
                diff.setText(hint == null ? "" : hint);
                diff.setVisibility(hint == null || hint.isEmpty() ? View.GONE : View.VISIBLE);
            }
        }

        private void bindWatch(View row, @Nullable String playId, @Nullable OfflineWatchHistory.Progress watched,
                               @Nullable CharSequence label) {
            TextView watch = row.findViewById(R.id.row_watch);
            View play = row.findViewById(R.id.row_play);
            watch.setText(label);
            watch.setVisibility(label == null ? View.GONE : View.VISIBLE);
            play.setVisibility(playId == null ? View.GONE : View.VISIBLE);
            play.setContentDescription(getString(watched == null ? R.string.downloads_action_play : watched.playLabel()));
            play.setOnClickListener(playId == null ? null : view -> {
                if (canPlay(playId)) OfflinePlayerActivity.start(DownloadListActivity.this, playId);
            });
        }
    }
}
