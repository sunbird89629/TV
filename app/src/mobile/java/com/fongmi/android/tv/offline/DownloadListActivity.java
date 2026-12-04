package com.fongmi.android.tv.offline;

import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class DownloadListActivity extends AppCompatActivity implements DownloadManager.Listener {

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final Runnable progress = this::updateProgress;
    private final Set<String> collapsed = new HashSet<>();
    private final OfflineSeriesStore.Listener seriesListener = this::onSeriesChanged;
    private OfflineDownloads downloads;
    private OfflineSeriesStore series;
    private ListView list;
    private TextView empty;
    private RowAdapter adapter;
    private List<Download> records = Collections.emptyList();
    private Map<String, Download> recordsById = Collections.emptyMap();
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
        adapter = new RowAdapter();
        list.setAdapter(adapter);
        list.setEmptyView(empty);
        list.setOnItemClickListener((parent, row, position, id) -> onRowClicked(adapter.getItem(position)));
        try {
            series = new OfflineSeriesStore(this);
        } catch (RuntimeException ignored) {
            // The downloads list still works for single records without the grouping index.
            series = null;
        }
        try {
            downloads = OfflineDownloads.get(this);
        } catch (RuntimeException error) {
            empty.setText(R.string.downloads_load_error);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        refreshPending = false;
        if (series != null) series.addListener(seriesListener);
        if (downloads != null) {
            downloads.manager().addListener(this);
            reload();
            updateProgress();
        } else {
            renderRows();
        }
    }

    @Override
    protected void onStop() {
        visible = false;
        main.removeCallbacks(progress);
        if (downloads != null) downloads.manager().removeListener(this);
        if (series != null) series.removeListener(seriesListener);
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
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void onSeriesChanged() {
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

    private void showRecords(List<Download> loaded) {
        reading = false;
        if (!visible) return;
        if (loaded == null) {
            records = Collections.emptyList();
            recordsById = Collections.emptyMap();
            empty.setText(R.string.downloads_load_error);
            Toast.makeText(this, R.string.downloads_load_error, Toast.LENGTH_SHORT).show();
        } else {
            loaded.sort((first, second) -> Long.compare(second.startTimeMs, first.startTimeMs));
            records = Collections.unmodifiableList(loaded);
            Map<String, Download> byId = new HashMap<>();
            for (Download record : records) byId.put(record.request.id, record);
            recordsById = Collections.unmodifiableMap(byId);
            empty.setText(R.string.downloads_empty);
        }
        renderRows();
        if (refreshPending) {
            refreshPending = false;
            reload();
        }
    }

    /**
     * Builds the visible mix of grouped series, their nested episodes, and every download record
     * that is not referenced by a group. Records are never consumed: a grouped episode resolves
     * its state from the same media3 record that the single row used.
     */
    private void renderRows() {
        if (adapter == null) return;
        List<OfflineSeriesStore.Series> groups;
        try {
            groups = series == null ? Collections.emptyList() : series.list();
        } catch (RuntimeException ignored) {
            groups = Collections.emptyList();
        }
        List<Row> rows = new ArrayList<>();
        Set<String> grouped = new HashSet<>();
        for (OfflineSeriesStore.Series group : groups) {
            if (group.episodes().isEmpty()) continue;
            for (OfflineSeriesStore.Episode episode : group.episodes()) grouped.add(episode.id());
            rows.add(new GroupRow(group));
            if (!collapsed.contains(group.id())) {
                for (OfflineSeriesStore.Episode episode : group.episodes()) {
                    rows.add(new EpisodeRow(group, episode));
                }
            }
        }
        for (Download record : records) {
            if (!grouped.contains(record.request.id)) rows.add(new RecordRow(record));
        }
        adapter.submit(rows);
    }

    private void onRowClicked(Row row) {
        if (row == null) return;
        if (row instanceof GroupRow group) {
            if (!collapsed.remove(group.series().id())) collapsed.add(group.series().id());
            renderRows();
        } else if (row instanceof EpisodeRow episode) {
            Download record = recordFor(episode.episode().id());
            if (record == null) {
                // No media3 record means it is not queued. The request has to be submitted again
                // from the episode entry; the retry hint is the same as for a failed download.
                Toast.makeText(this, R.string.downloads_retry_hint, Toast.LENGTH_LONG).show();
            } else {
                showActions(record);
            }
        } else if (row instanceof RecordRow record) {
            showActions(record.download());
        }
    }

    private void updateProgress() {
        if (!visible) return;
        if (downloads != null) {
            boolean active = downloads.manager().getCurrentDownloads().stream()
                    .anyMatch(download -> download.state == Download.STATE_DOWNLOADING);
            if (active && adapter != null) adapter.notifyDataSetChanged();
        }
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

    private Download recordFor(String id) {
        if (id == null) return null;
        Download snapshot = recordsById.get(id);
        return snapshot == null ? null : currentRecord(snapshot);
    }

    private Download currentRecord(Download record) {
        if (downloads == null || record == null) return record;
        for (Download current : downloads.manager().getCurrentDownloads()) {
            if (current.request.id.equals(record.request.id)) return current;
        }
        return record;
    }

    private CharSequence describeGroup(OfflineSeriesStore.Series group) {
        int total = group.episodes().size();
        int completed = 0;
        int active = 0;
        int removing = 0;
        int paused = 0;
        int failed = 0;
        int queued = 0;
        int skipped = 0;
        int missing = 0;
        for (OfflineSeriesStore.Episode episode : group.episodes()) {
            Download record = recordFor(episode.id());
            if (record == null) {
                if (episode.state() == OfflineSeriesStore.State.FAILED) failed++;
                else if (episode.state() == OfflineSeriesStore.State.SKIPPED) skipped++;
                else missing++;
                continue;
            }
            switch (record.state) {
                case Download.STATE_COMPLETED -> completed++;
                case Download.STATE_DOWNLOADING -> active++;
                case Download.STATE_REMOVING, Download.STATE_RESTARTING -> removing++;
                case Download.STATE_STOPPED -> paused++;
                case Download.STATE_FAILED -> failed++;
                default -> queued++;
            }
        }
        int label;
        if (total > 0 && completed == total) label = R.string.downloads_completed;
        else if (active > 0) label = R.string.downloads_active;
        else if (removing > 0) label = R.string.downloads_removing;
        else if (paused > 0) label = R.string.downloads_paused;
        else if (failed > 0) label = R.string.downloads_failed;
        else if (skipped > 0) label = R.string.series_skipped;
        else if (missing > 0) label = R.string.series_ready_retry;
        else if (queued > 0) label = downloads.manager().isWaitingForRequirements()
                ? R.string.downloads_waiting_network : R.string.downloads_queued;
        else label = R.string.series_ready_retry;
        String count = getString(R.string.series_count_progress, completed, total);
        String summary = getString(R.string.downloads_progress, count, getString(label));
        String labels = labels(group);
        return labels.isEmpty() ? summary : getString(R.string.downloads_progress, labels, summary);
    }

    private String labels(OfflineSeriesStore.Series group) {
        String line = group.line();
        String quality = group.quality();
        if (line == null || line.isEmpty()) return quality == null ? "" : quality;
        if (quality == null || quality.isEmpty()) return line;
        return getString(R.string.downloads_progress, line, quality);
    }

    private CharSequence groupTitle(OfflineSeriesStore.Series group) {
        int marker = collapsed.contains(group.id()) ? R.string.series_marker_collapsed : R.string.series_marker_expanded;
        return displayTitle(group) + " " + getString(marker);
    }

    private String displayTitle(OfflineSeriesStore.Series group) {
        String title = group.title();
        return title == null || title.trim().isEmpty() ? getString(R.string.series_default_title) : title;
    }

    private CharSequence describeEpisode(OfflineSeriesStore.Episode episode) {
        Download record = recordFor(episode.id());
        if (record != null) return describe(record);
        // No media3 record: never claim the producer's queued/pending bookkeeping as "queued".
        // The state may be from before a process restart or from a removed record.
        return switch (episode.state()) {
            case FAILED -> getString(R.string.downloads_failed);
            case SKIPPED -> describeSkip(episode.reason());
            case PENDING, QUEUED -> getString(R.string.series_ready_retry);
        };
    }

    /**
     * Localizes one closed skip reason. Rows written before reasons existed, and codes this build
     * does not know, keep the generic skip label instead of showing a raw value.
     */
    private CharSequence describeSkip(@Nullable OfflineSeriesStore.Reason reason) {
        if (reason == null) return getString(R.string.series_skipped);
        int label = switch (reason) {
            case SOURCE_CHANGED -> R.string.series_skip_source_changed;
            case NO_SOURCE -> R.string.series_skip_no_source;
            case UNSUPPORTED_SOURCE -> R.string.series_skip_unsupported_source;
            case REQUIRES_PARSE -> R.string.series_skip_requires_parse;
            case REQUIRES_PARSE_SOURCE_FLAG -> R.string.series_skip_requires_parse_source_flag;
            case REQUIRES_PARSE_CONFIG -> R.string.series_skip_requires_parse_config;
            case REQUIRES_PARSE_PLAY_URL -> R.string.series_skip_requires_parse_play_url;
            case PLAYBACK_AUTH -> R.string.series_skip_playback_auth;
            case EXPANDED_EPISODE -> R.string.series_skip_expanded_episode;
            case LINE_CHANGED -> R.string.series_skip_line_changed;
            case QUALITY_MISMATCH -> R.string.series_skip_quality_mismatch;
            case PLAN_UNAVAILABLE -> R.string.series_skip_plan_unavailable;
            case PLAN_NOT_RESOLVED -> R.string.series_skip_plan_not_resolved;
            case PLAN_LIVE -> R.string.series_skip_plan_live;
            case PLAN_DRM -> R.string.series_skip_plan_drm;
            case PLAN_UNSUPPORTED_SOURCE -> R.string.series_skip_plan_unsupported_source;
            case PLAN_UNSUPPORTED_MULTIPLE -> R.string.series_skip_plan_unsupported_multiple;
            case PLAN_UNSUPPORTED_FORMAT -> R.string.series_skip_plan_unsupported_format;
            case TARGET_CHANGED -> R.string.series_skip_target_changed;
        };
        return getString(R.string.series_skip_with_reason, getString(R.string.series_skipped), getString(label));
    }

    private CharSequence episodeTitle(OfflineSeriesStore.Series group, OfflineSeriesStore.Episode episode) {
        String title = episode.title();
        if (title == null || title.trim().isEmpty()) title = episode.id();
        else title = stripSeriesPrefix(group, title);
        return getString(R.string.series_episode_title, title);
    }

    /**
     * The single-episode record title is "series · episode". Inside a group the header already
     * shows the series, so the repeated prefix is dropped only when it matches exactly.
     */
    private String stripSeriesPrefix(OfflineSeriesStore.Series group, String title) {
        String seriesTitle = group.title();
        if (seriesTitle == null || seriesTitle.isEmpty()) return title;
        String prefix = seriesTitle + " · ";
        if (!title.startsWith(prefix) || title.length() == prefix.length()) return title;
        return title.substring(prefix.length());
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

    private abstract static class Row {
    }

    private static final class GroupRow extends Row {
        private final OfflineSeriesStore.Series series;

        private GroupRow(OfflineSeriesStore.Series series) {
            this.series = series;
        }

        private OfflineSeriesStore.Series series() {
            return series;
        }
    }

    private static final class EpisodeRow extends Row {
        private final OfflineSeriesStore.Series series;
        private final OfflineSeriesStore.Episode episode;

        private EpisodeRow(OfflineSeriesStore.Series series, OfflineSeriesStore.Episode episode) {
            this.series = series;
            this.episode = episode;
        }

        private OfflineSeriesStore.Series series() {
            return series;
        }

        private OfflineSeriesStore.Episode episode() {
            return episode;
        }
    }

    private static final class RecordRow extends Row {
        private final Download download;

        private RecordRow(Download download) {
            this.download = download;
        }

        private Download download() {
            return download;
        }
    }

    private final class RowAdapter extends BaseAdapter {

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
        public View getView(int position, View recycled, ViewGroup parent) {
            View row = recycled == null
                    ? inflater.inflate(android.R.layout.simple_list_item_2, parent, false)
                    : recycled;
            Row item = getItem(position);
            TextView title = row.findViewById(android.R.id.text1);
            TextView status = row.findViewById(android.R.id.text2);
            if (item instanceof GroupRow group) {
                title.setTypeface(Typeface.DEFAULT_BOLD);
                title.setText(groupTitle(group.series()));
                status.setText(describeGroup(group.series()));
                boolean isCollapsed = collapsed.contains(group.series().id());
                row.setContentDescription(getString(isCollapsed ? R.string.series_expand : R.string.series_collapse, displayTitle(group.series())));
            } else {
                title.setTypeface(Typeface.DEFAULT);
                row.setContentDescription(null);
                if (item instanceof EpisodeRow episode) {
                    title.setText(episodeTitle(episode.series(), episode.episode()));
                    status.setText(describeEpisode(episode.episode()));
                } else if (item instanceof RecordRow record) {
                    Download current = currentRecord(record.download());
                    title.setText(downloads.title(current.request));
                    status.setText(describe(current));
                } else {
                    title.setText("");
                    status.setText("");
                }
            }
            return row;
        }
    }
}
