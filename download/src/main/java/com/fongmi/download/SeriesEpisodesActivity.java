package com.fongmi.download;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.format.Formatter;
import android.text.style.ForegroundColorSpan;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Episodes of one series: per-episode state, pause/resume, retry/restore and removal. */
public final class SeriesEpisodesActivity extends AppCompatActivity implements DownloadManager.Listener {

    private final Runnable artworkListener = this::bindArtwork;

    private static final String EXTRA_GROUP_ID = "group_id";
    static final String ACTION_OPEN_SERIES_EPISODES = "com.fongmi.download.action.OPEN_SERIES_EPISODES";
    private static final Pattern OWN_EPISODE_PREFIX = Pattern.compile(
            "(?i)^(?:第\\s*\\d{1,4}\\s*[集话話期回]|(?:episode|ep|e)\\.?\\s*\\d{1,4}\\b|"
                    + "\\d{1,4}(?:\\s*[集话話期回])?(?:\\s|[·:：._-]|$))");

    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService reader = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final OfflineSeriesStore.Listener seriesListener = this::reload;
    private final OfflineFollowStore.Listener followListener = this::render;
    private final OfflineSpeedMonitor.Listener speedListener = this::onTransferSpeed;
    private final SharedPreferences.OnSharedPreferenceChangeListener watchListener = (preferences, id) -> {
        if (this.visible && this.recordsById.containsKey(id)) render();
    };

    private OfflineDownloads downloads;
    private OfflineSeriesStore series;
    private OfflineFollowStore followStore;
    private String groupId;
    private ListView list;
    private TextView titleView;
    private TextView metaView;
    private TextView stateView;
    private TextView countView;
    private TextView speedValue;
    private MaterialButton seriesFollowButton;
    private MaterialButton onlineButton;
    private MaterialButton pauseButton;
    private MaterialButton playAllButton;
    private MaterialButton watchResumeButton;
    private MaterialButton retryButton;
    private MaterialButton restoreButton;
    private MaterialButton deleteButton;
    private View deleteSpace;
    private EpisodeAdapter adapter;
    private List<Download> records = Collections.emptyList();
    private Map<String, Download> recordsById = Collections.emptyMap();
    private boolean visible;
    private boolean reading;
    private boolean refreshPending;
    private TransferSpeedSampler.Snapshot speedSnapshot = OfflineSpeedMonitor.emptySnapshot();

    public static void start(Context context, String groupId) {
        context.startActivity(createIntent(context, groupId));
    }

    static Intent createIntent(Context context, String groupId) {
        return new Intent(context, SeriesEpisodesActivity.class)
                .putExtra(EXTRA_GROUP_ID, groupId);
    }

    static Intent notificationIntent(Context context, String groupId) {
        return createIntent(context, groupId)
                .setAction(ACTION_OPEN_SERIES_EPISODES)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        groupId = getIntent().getStringExtra(EXTRA_GROUP_ID);
        if (groupId == null) {
            finish();
            return;
        }
        setContentView(R.layout.activity_series_episodes);
        findViewById(R.id.series_back).setOnClickListener(view -> finish());
        titleView = findViewById(R.id.series_title);
        metaView = findViewById(R.id.series_meta);
        stateView = findViewById(R.id.series_state);
        countView = findViewById(R.id.series_count);
        speedValue = findViewById(R.id.speed_value);
        OfflineSpeedUi.bindTotal(speedValue, OfflineSpeedMonitor.emptySnapshot());
        seriesFollowButton = findViewById(R.id.series_follow);
        onlineButton = findViewById(R.id.series_open_online);
        pauseButton = findViewById(R.id.series_pause);
        playAllButton = findViewById(R.id.series_play_all);
        watchResumeButton = findViewById(R.id.series_watch_resume);
        retryButton = findViewById(R.id.series_retry);
        restoreButton = findViewById(R.id.series_restore);
        deleteButton = findViewById(R.id.series_delete);
        deleteSpace = findViewById(R.id.series_delete_space);
        list = findViewById(R.id.series_list);
        adapter = new EpisodeAdapter();
        list.setAdapter(adapter);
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
        seriesFollowButton.setOnClickListener(view -> onFollowClick());
        onlineButton.setOnClickListener(view -> openOnline());
        retryButton.setOnClickListener(view -> retryEpisodes(groupId, retryIds()));
        restoreButton.setOnClickListener(view -> retryEpisodes(groupId, restoreIds()));
        deleteButton.setOnClickListener(view -> confirmDeleteGroup());
        pauseButton.setOnClickListener(view -> toggleGroupPause());
        playAllButton.setOnClickListener(view -> playFirstCompleted());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) return;
        setIntent(intent);
        String requested = intent.getStringExtra(EXTRA_GROUP_ID);
        if (requested == null || requested.trim().isEmpty()) return;
        requested = requested.trim();
        if (!requested.equals(groupId)) {
            groupId = requested;
            records = Collections.emptyList();
            recordsById = Collections.emptyMap();
            if (visible) render();
        }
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
        if (downloads != null) {
            downloads.manager().addListener(this);
            downloads.watchHistory().addListener(watchListener);
        }
        OfflineSpeedMonitor.get().addListener(downloads, speedListener);
        reload();
    }

    @Override
    protected void onStop() {
        visible = false;
        OfflineSpeedMonitor.get().removeListener(speedListener);
        if (downloads != null) {
            downloads.manager().removeListener(this);
            downloads.watchHistory().removeListener(watchListener);
        }
        if (followStore != null) followStore.removeListener(followListener);
        if (series != null) series.removeListener(seriesListener);
        OfflineArtwork.get(this).removeListener(artworkListener);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        reader.shutdownNow();
        super.onDestroy();
    }

    private void onTransferSpeed(TransferSpeedSampler.Snapshot snapshot) {
        speedSnapshot = snapshot == null ? OfflineSpeedMonitor.emptySnapshot() : snapshot;
        OfflineSpeedUi.bindTotal(speedValue, speedSnapshot);
        if (adapter != null && visible) adapter.refreshSpeeds();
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
            records = Collections.emptyList();
            recordsById = Collections.emptyMap();
        } else {
            records = Collections.unmodifiableList(loaded);
            Map<String, Download> byId = new HashMap<>();
            for (Download record : records) {
                if (record.request != null) byId.put(record.request.id, record);
            }
            recordsById = Collections.unmodifiableMap(byId);
        }
        render();
        if (refreshPending) {
            refreshPending = false;
            reload();
        }
    }

    private void render() {
        if (adapter == null) return;
        OfflineSeriesStore.Series group = findGroup();
        if (group == null) {
            finish();
            return;
        }
        List<OfflineSeriesStore.Episode> episodes = orderedEpisodes(group);
        GroupStats stats = stats(group, episodes);
        bindArtwork();
        titleView.setText(displayTitle(group));
        String labels = labels(group);
        String count = getString(R.string.downloads_task_count, stats.total);
        metaView.setText(labels.isEmpty() ? count : getString(R.string.downloads_progress, labels, count));
        stateView.setText(stateLine(stats));
        countView.setText(count);
        OfflineSeriesStore.GroupSource source = series.source(groupId);
        onlineButton.setVisibility(source != null && source.source() != null && !source.episodes().isEmpty()
                ? View.VISIBLE : View.GONE);
        bindGroupActions(group, episodes, stats);
        refreshFollowPill(stats);
        adapter.submit(episodes, group, stats);
    }

    private void openOnline() {
        if (!OfflineSeriesDownloads.openOnline(this, series, groupId)) {
            Toast.makeText(this, R.string.series_online_source_unavailable, Toast.LENGTH_SHORT).show();
        }
    }

    private void bindArtwork() {
        OfflineArtwork.get(this).bind(findViewById(R.id.series_cover),
                series == null ? null : series.artworkKey(groupId));
    }

    private void refreshFollowPill(GroupStats stats) {
        OfflineFollowCandidate candidate = OfflineSeriesDownloads.followCandidate(this, groupId);
        boolean allDone = stats.total > 0 && stats.completed >= stats.total;
        if (seriesFollowButton == null || candidate == null || candidate.episodes().size() < 2 || allDone) {
            if (seriesFollowButton != null) seriesFollowButton.setVisibility(View.GONE);
            return;
        }
        String followId = candidate.groupId();
        boolean following = false;
        try {
            following = followId != null && followStore != null && followStore.find(followId) != null;
        } catch (RuntimeException ignored) {
            // Treat as not following.
        }
        int black = ContextCompat.getColor(this, R.color.offline_black);
        int white = ContextCompat.getColor(this, R.color.offline_white);
        int track = ContextCompat.getColor(this, R.color.offline_track);
        seriesFollowButton.setVisibility(View.VISIBLE);
        seriesFollowButton.setText(following
                ? R.string.offline_follow_series_following_pill
                : R.string.offline_follow_series_pill);
        seriesFollowButton.setBackgroundTintList(ColorStateList.valueOf(following ? black : track));
        seriesFollowButton.setTextColor(following ? white : black);
        seriesFollowButton.setIconTint(ColorStateList.valueOf(following ? white : black));
    }

    private void onFollowClick() {
        OfflineFollowCandidate candidate = OfflineSeriesDownloads.followCandidate(this, groupId);
        if (candidate == null || candidate.episodes().size() < 2) return;
        String followId = candidate.groupId();
        if (followId == null) return;
        boolean following = false;
        try {
            following = followStore != null && followStore.find(followId) != null;
        } catch (RuntimeException ignored) {
            // Treat as not following.
        }
        if (following) FollowManageDialog.show(this, followId, this::render);
        else FollowEnableDialog.show(this, candidate, this::render);
    }

    private void bindGroupActions(OfflineSeriesStore.Series group,
                                  List<OfflineSeriesStore.Episode> episodes, GroupStats stats) {
        boolean allDone = stats.total > 0 && stats.completed >= stats.total;
        OfflineWatchHistory.EpisodeProgress resume = allDone && downloads != null
                ? downloads.watchHistory().latestEpisode(episodes, this::isPlayable, true) : null;
        boolean resumable = resume != null;
        watchResumeButton.setVisibility(resumable ? View.VISIBLE : View.GONE);
        if (resumable) {
            String target = resume.episode().id();
            watchResumeButton.setText(getString(R.string.offline_watch_resume_episode, episodeName(group, resume.episode())));
            watchResumeButton.setOnClickListener(view -> {
                if (isPlayable(target)) OfflinePlayerActivity.start(this, target);
            });
        } else {
            watchResumeButton.setOnClickListener(null);
        }
        playAllButton.setVisibility(allDone ? View.VISIBLE : View.GONE);
        int black = ContextCompat.getColor(this, R.color.offline_black);
        int white = ContextCompat.getColor(this, R.color.offline_white);
        int track = ContextCompat.getColor(this, R.color.offline_track);
        playAllButton.setBackgroundTintList(ColorStateList.valueOf(resumable ? track : black));
        playAllButton.setTextColor(resumable ? black : white);
        playAllButton.setIconResource(resumable ? 0 : R.drawable.offline_ic_play);
        deleteSpace.setVisibility(resumable ? View.VISIBLE : View.GONE);
        deleteButton.setBackgroundTintList(ColorStateList.valueOf(resumable ? Color.TRANSPARENT : track));
        deleteButton.setIconResource(resumable ? R.drawable.offline_ic_trash : 0);
        GroupAction action = groupAction(stats);
        if (allDone || action == GroupAction.NONE) {
            pauseButton.setVisibility(View.GONE);
        } else {
            pauseButton.setVisibility(View.VISIBLE);
            pauseButton.setText(action == GroupAction.PAUSE
                    ? R.string.downloads_series_pause : R.string.downloads_series_resume);
        }
        retryButton.setVisibility(stats.failed > 0 && !stats.groupPaused ? View.VISIBLE : View.GONE);
        restoreButton.setVisibility(stats.restorable > 0 && !stats.groupPaused && !stats.preparing
                ? View.VISIBLE : View.GONE);
        deleteButton.setVisibility(View.VISIBLE);
    }

    private boolean isPlayable(String id) {
        Download record = recordFor(id);
        return record != null && record.state == Download.STATE_COMPLETED;
    }

    private void playFirstCompleted() {
        OfflineSeriesStore.Series group = findGroup();
        if (group == null) return;
        for (OfflineSeriesStore.Episode episode : orderedEpisodes(group)) {
            Download record = recordFor(episode.id());
            if (record != null && record.state == Download.STATE_COMPLETED) {
                OfflinePlayerActivity.start(this, record.request.id);
                return;
            }
        }
    }

    private void toggleGroupPause() {
        OfflineSeriesStore.Series group = findGroup();
        if (group == null) return;
        List<String> ids = allGroupIds(group);
        if (ids.isEmpty()) return;
        if (OfflineSeriesDownloads.isPaused(this, group.id())) {
            OfflineSeriesDownloads.resume(this, group.id(), ids);
        } else {
            OfflineSeriesDownloads.pause(this, group.id(), ids);
        }
        render();
    }

    private void retryEpisodes(String groupId, List<String> episodeIds) {
        if (episodeIds.isEmpty()) return;
        if (downloads == null) {
            Toast.makeText(this, R.string.downloads_retry_hint, Toast.LENGTH_LONG).show();
            return;
        }
        List<String> resolvable = new ArrayList<>(episodeIds.size());
        boolean blocked = false;
        for (String id : episodeIds) {
            if (recordFor(id) != null || canResolve(groupId, id)) resolvable.add(id);
            else blocked = true;
        }
        if (!resolvable.isEmpty()) OfflineSeriesDownloads.retry(this, groupId, resolvable);
        if (blocked) Toast.makeText(this, R.string.downloads_retry_hint, Toast.LENGTH_LONG).show();
        render();
    }

    private boolean canResolve(String groupId, String episodeId) {
        try {
            return OfflineSeriesDownloads.canResolve(this, groupId, episodeId);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void confirmDeleteGroup() {
        OfflineSeriesStore.Series group = findGroup();
        if (group == null || downloads == null) return;
        List<String> ids = groupDeleteIds(group.id());
        if (ids.isEmpty()) return;
        OfflineDialogs.confirm(this, getString(R.string.downloads_confirm_title_group),
                getString(R.string.downloads_confirm_remove_group, ids.size(), groupConfirmName(group)),
                R.string.downloads_action_remove, () -> {
                    downloads.removeAll(ids);
                    finish();
                });
    }

    private void confirmDeleteEpisode(OfflineSeriesStore.Episode episode, @Nullable Download record) {
        if (downloads == null) return;
        OfflineSeriesStore.Series group = findGroup();
        if (group == null) return;
        String title = episodeName(group, episode);
        String message = record != null
                ? getString(R.string.downloads_confirm_remove, title)
                : getString(R.string.downloads_confirm_remove_store_entry, title);
        OfflineDialogs.confirm(this, getString(R.string.downloads_confirm_title_remove), message,
                R.string.downloads_action_remove, () -> {
                    downloads.remove(episode.id());
                    render();
                });
    }

    private void confirmRestartEpisode(String groupId, OfflineSeriesStore.Episode episode) {
        if (downloads == null) return;
        OfflineSeriesStore.Series group = findGroup();
        if (group == null || !groupId.equals(group.id())) return;
        String title = episodeName(group, episode);
        OfflineDialogs.confirm(this, getString(R.string.downloads_confirm_title_restart),
                getString(R.string.downloads_confirm_restart, title),
                R.string.downloads_action_restart_download, () -> {
                    boolean accepted = OfflineSeriesDownloads.restartEpisode(this, groupId, episode.id());
                    if (!accepted) {
                        Toast.makeText(this, R.string.downloads_retry_hint, Toast.LENGTH_LONG).show();
                    }
                    render();
                });
    }

    private void onEpisodeAction(EpisodeAction action, String episodeId) {
        OfflineSeriesStore.Series group = findGroup();
        if (group == null || action == EpisodeAction.NONE) return;
        switch (action) {
            case PLAY -> {
                Download record = recordFor(episodeId);
                if (record != null) OfflinePlayerActivity.start(this, record.request.id);
                return;
            }
            case PAUSE -> OfflineSeriesDownloads.pauseEpisode(this, group.id(), episodeId);
            case RESUME -> {
                if (!OfflineSeriesDownloads.resumeEpisode(this, group.id(), episodeId)) {
                    Toast.makeText(this, R.string.downloads_retry_hint, Toast.LENGTH_LONG).show();
                }
            }
            case RETRY, RESTORE -> {
                retryEpisodes(group.id(), Collections.singletonList(episodeId));
                return;
            }
            default -> {
                return;
            }
        }
        render();
    }

    private OfflineSeriesStore.Series findGroup() {
        if (series == null || groupId == null) return null;
        try {
            for (OfflineSeriesStore.Series group : series.list()) {
                if (groupId.equals(group.id())) return group;
            }
        } catch (RuntimeException ignored) {
            // Fall through to the not-found result.
        }
        return null;
    }

    private String displayTitle(OfflineSeriesStore.Series group) {
        String title = group.title();
        return title == null || title.trim().isEmpty() ? getString(R.string.series_default_title) : title;
    }

    private String labels(OfflineSeriesStore.Series group) {
        String line = group.line();
        String quality = group.quality();
        if (line == null || line.isEmpty()) return quality == null ? "" : quality;
        if (quality == null || quality.isEmpty()) return line;
        return getString(R.string.downloads_progress, line, quality);
    }

    private String groupConfirmName(OfflineSeriesStore.Series group) {
        String labels = labels(group);
        return labels.isEmpty() ? displayTitle(group)
                : getString(R.string.downloads_progress, displayTitle(group), labels);
    }

    private CharSequence stateLine(GroupStats stats) {
        StringBuilder line = new StringBuilder(getString(R.string.series_completed_count,
                stats.completed, stats.total));
        if (stats.active > 0) {
            line.append(" · ").append(getString(R.string.series_chip_count,
                    getString(R.string.downloads_active), stats.active));
        }
        if (stats.groupPaused && stats.paused > 0) {
            line.append(" · ").append(getString(R.string.series_chip_count,
                    getString(R.string.downloads_paused), stats.paused));
        }
        if (stats.failed > 0) {
            line.append(" · ").append(getString(R.string.series_chip_count,
                    getString(R.string.downloads_failed), stats.failed));
        }
        return line;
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

    private List<String> allGroupIds(OfflineSeriesStore.Series group) {
        List<String> ids = new ArrayList<>(group.episodes().size());
        for (OfflineSeriesStore.Episode episode : group.episodes()) ids.add(episode.id());
        return ids;
    }

    private List<String> retryIds() {
        OfflineSeriesStore.Series group = findGroup();
        if (group == null) return Collections.emptyList();
        List<String> ids = new ArrayList<>();
        for (OfflineSeriesStore.Episode episode : visibleEpisodes(group)) {
            if (isFailed(episode, recordsById.get(episode.id()))) ids.add(episode.id());
        }
        return ids;
    }

    private List<String> restoreIds() {
        OfflineSeriesStore.Series group = findGroup();
        if (group == null) return Collections.emptyList();
        List<String> ids = new ArrayList<>();
        for (OfflineSeriesStore.Episode episode : visibleEpisodes(group)) {
            if (recordsById.get(episode.id()) != null) continue;
            if (episode.state() == OfflineSeriesStore.State.PENDING) ids.add(episode.id());
        }
        return ids;
    }

    private List<String> groupDeleteIds(String groupId) {
        OfflineSeriesStore.Series group = findGroup();
        if (group == null) return Collections.emptyList();
        List<String> ids = new ArrayList<>();
        for (OfflineSeriesStore.Episode episode : group.episodes()) {
            if (!removed(groupId, episode.id())) ids.add(episode.id());
        }
        return ids;
    }

    private static boolean isFailed(OfflineSeriesStore.Episode episode, @Nullable Download record) {
        if (episode.state() == OfflineSeriesStore.State.SKIPPED) return false;
        if (record != null) return record.state == Download.STATE_FAILED;
        return episode.state() == OfflineSeriesStore.State.FAILED;
    }

    private Download recordFor(String id) {
        Download snapshot = recordsById.get(id);
        if (snapshot == null) return null;
        if (downloads == null) return snapshot;
        for (Download current : downloads.manager().getCurrentDownloads()) {
            if (current.request.id.equals(snapshot.request.id)) return current;
        }
        return snapshot;
    }

    private GroupAction groupAction(GroupStats stats) {
        if (stats.groupPaused) return GroupAction.RESUME;
        if (stats.preparing || stats.active > 0 || stats.queued > 0 || stats.restarting > 0) {
            return GroupAction.PAUSE;
        }
        return GroupAction.NONE;
    }

    private EpisodeAction episodeAction(@Nullable Download record, @Nullable OfflineSeriesStore.Episode episode,
                                        boolean groupPaused, boolean preparing) {
        OfflineEpisodeActionRules.Action action = OfflineEpisodeActionRules.primary(
                mediaState(record), storedState(episode), groupPaused, preparing);
        return switch (action) {
            case PLAY -> EpisodeAction.PLAY;
            case PAUSE -> EpisodeAction.PAUSE;
            case RESUME -> EpisodeAction.RESUME;
            case RETRY -> EpisodeAction.RETRY;
            case RESTORE -> EpisodeAction.RESTORE;
            default -> EpisodeAction.NONE;
        };
    }

    private static OfflineEpisodeActionRules.State mediaState(@Nullable Download record) {
        if (record == null) return OfflineEpisodeActionRules.State.NONE;
        return switch (record.state) {
            case Download.STATE_COMPLETED -> OfflineEpisodeActionRules.State.COMPLETED;
            case Download.STATE_DOWNLOADING -> OfflineEpisodeActionRules.State.DOWNLOADING;
            case Download.STATE_STOPPED -> OfflineEpisodeActionRules.State.PAUSED;
            case Download.STATE_FAILED -> OfflineEpisodeActionRules.State.FAILED;
            case Download.STATE_REMOVING -> OfflineEpisodeActionRules.State.REMOVING;
            case Download.STATE_RESTARTING -> OfflineEpisodeActionRules.State.RESTARTING;
            default -> OfflineEpisodeActionRules.State.QUEUED;
        };
    }

    private static OfflineEpisodeActionRules.EpisodeState storedState(@Nullable OfflineSeriesStore.Episode episode) {
        if (episode == null) return OfflineEpisodeActionRules.EpisodeState.NONE;
        return switch (episode.state()) {
            case PENDING -> OfflineEpisodeActionRules.EpisodeState.PENDING;
            case QUEUED -> OfflineEpisodeActionRules.EpisodeState.QUEUED;
            case FAILED -> OfflineEpisodeActionRules.EpisodeState.FAILED;
            case SKIPPED -> OfflineEpisodeActionRules.EpisodeState.SKIPPED;
        };
    }

    private CharSequence episodeLabel(@Nullable OfflineSeriesStore.Episode episode, @Nullable Download record,
                                      boolean groupPaused, boolean preparing, boolean released) {
        if (record == null) {
            if (episode == null) return "";
            if (groupPaused && episode.state() == OfflineSeriesStore.State.PENDING
                    && !(released && preparing)) {
                return getString(R.string.downloads_paused);
            }
            return switch (episode.state()) {
                case FAILED -> describeFailure(episode.reason());
                case SKIPPED -> describeSkip(episode.reason());
                case PENDING, QUEUED -> preparing
                        ? getString(R.string.series_state_preparing) : getString(R.string.series_ready_retry);
            };
        }
        if (record.state == Download.STATE_FAILED) {
            if (episode != null && episode.state() == OfflineSeriesStore.State.SKIPPED) {
                return describeSkip(episode.reason());
            }
            if (episode != null && episode.state() == OfflineSeriesStore.State.FAILED) {
                return describeFailure(episode.reason());
            }
            return getString(R.string.downloads_failed);
        }
        return stateLabel(record);
    }

    private int reasonLabel(@Nullable OfflineSeriesStore.Reason reason) {
        if (reason == null) return 0;
        return switch (reason) {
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
            case RESOLUTION_FAILED -> R.string.series_fail_resolution_failed;
            case PREPARATION_FAILED -> R.string.series_fail_preparation_failed;
            case TRANSFER_FAILED -> R.string.series_fail_transfer_failed;
            case MEDIA_ACCESS_DENIED -> R.string.series_fail_media_access_denied;
            case MEDIA_NOT_FOUND -> R.string.series_fail_media_not_found;
            case MEDIA_SERVER_ERROR -> R.string.series_fail_media_server_error;
        };
    }

    private CharSequence describeSkip(@Nullable OfflineSeriesStore.Reason reason) {
        int label = reasonLabel(reason);
        if (label == 0) return getString(R.string.series_skipped);
        return getString(R.string.series_skip_with_reason,
                getString(R.string.series_skipped), getString(label));
    }

    private CharSequence describeFailure(@Nullable OfflineSeriesStore.Reason reason) {
        int label = reasonLabel(reason);
        if (label == 0) return getString(R.string.downloads_failed);
        return getString(R.string.downloads_progress, getString(R.string.downloads_failed), getString(label));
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

    private CharSequence join(CharSequence label, @Nullable CharSequence detail) {
        return detail == null || detail.length() == 0 ? label
                : getString(R.string.downloads_progress, label, detail);
    }

    private String episodeName(OfflineSeriesStore.Series group, OfflineSeriesStore.Episode episode) {
        return OfflineEpisodeOrder.episodeName(group, episode);
    }

    private static boolean hasOwnEpisodePrefix(OfflineEpisodeOrder.RowTitle title) {
        return !title.generic() && !title.text().isEmpty()
                && OWN_EPISODE_PREFIX.matcher(title.text()).find();
    }

    private void bindEpisodeSpeed(View row, OfflineSeriesStore.Episode episode,
                                  @Nullable Download record, boolean groupPaused) {
        TextView speed = row.findViewById(R.id.episode_speed);
        if (speed == null) return;
        boolean released = downloads != null && downloads.isReleasedFromGroupPause(episode.id());
        if (!OfflineEpisodeActionRules.showsTransferSpeed(mediaState(record), groupPaused, released)) {
            speed.setVisibility(View.GONE);
            speed.setText("");
            return;
        }
        speed.setText(TransferSpeedSampler.formatSpeed(speedSnapshot.bytesPerSecond(episode.id())));
        speed.setVisibility(View.VISIBLE);
    }

    private List<OfflineSeriesStore.Episode> orderedEpisodes(OfflineSeriesStore.Series group) {
        return OfflineEpisodeOrder.order(group.title(), visibleEpisodes(group));
    }

    private final class EpisodeAdapter extends BaseAdapter {

        private final LayoutInflater inflater = LayoutInflater.from(SeriesEpisodesActivity.this);
        private List<OfflineSeriesStore.Episode> episodes = Collections.emptyList();
        private OfflineSeriesStore.Series group;
        private GroupStats stats;

        private void submit(List<OfflineSeriesStore.Episode> episodes, OfflineSeriesStore.Series group,
                            GroupStats stats) {
            this.episodes = List.copyOf(episodes);
            this.group = group;
            this.stats = stats;
            notifyDataSetChanged();
        }

        private void refreshSpeeds() {
            if (list == null || stats == null) return;
            int first = list.getFirstVisiblePosition();
            for (int index = 0; index < list.getChildCount(); index++) {
                int position = first + index;
                if (position < 0 || position >= getCount()) continue;
                View row = list.getChildAt(index);
                OfflineSeriesStore.Episode episode = getItem(position);
                if (row == null || episode == null) continue;
                bindEpisodeSpeed(row, episode, recordFor(episode.id()), stats.groupPaused);
            }
        }

        @Override
        public int getCount() {
            return episodes.size();
        }

        @Override
        public OfflineSeriesStore.Episode getItem(int position) {
            return episodes.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View recycled, ViewGroup parent) {
            View row = recycled == null
                    ? inflater.inflate(R.layout.item_download_episode_row, parent, false) : recycled;
            OfflineSeriesStore.Episode episode = getItem(position);
            Download record = recordFor(episode.id());
            TextView number = row.findViewById(R.id.episode_number);
            TextView title = row.findViewById(R.id.episode_title);
            TextView status = row.findViewById(R.id.episode_status);
            TextView watch = row.findViewById(R.id.episode_watch);
            LinearProgressIndicator progress = row.findViewById(R.id.episode_progress);
            ImageView action = row.findViewById(R.id.episode_action);
            View pausedActionsView = row.findViewById(R.id.episode_paused_actions);
            MaterialButton resumeButton = row.findViewById(R.id.episode_resume);
            MaterialButton restartButton = row.findViewById(R.id.episode_restart);
            ImageView delete = row.findViewById(R.id.episode_delete);

            OfflineEpisodeOrder.RowTitle rowTitle =
                    OfflineEpisodeOrder.rowTitle(episodeName(group, episode));
            boolean released = downloads != null && downloads.isReleasedFromGroupPause(episode.id());
            CharSequence label = episodeLabel(episode, record, stats.groupPaused, stats.preparing, released);
            CharSequence size = record == null ? null : sizeText(record);
            OfflineEpisodeActionRules.State media = mediaState(record);
            OfflineEpisodeActionRules.EpisodeState stored = storedState(episode);
            boolean pausedRow = OfflineEpisodeActionRules.isPausedRow(media, stored, stats.groupPaused);
            boolean busy = (downloads != null && downloads.isEpisodeBusy(episode.id()))
                    || (record == null && released && stats.preparing);
            boolean pausedActions = OfflineEpisodeActionRules.allowsPausedActions(
                    pausedRow, stats.groupPaused, removed(group.id(), episode.id()), busy);

            number.setTextColor(ContextCompat.getColor(SeriesEpisodesActivity.this,
                    record != null && record.state == Download.STATE_DOWNLOADING
                            ? R.color.offline_red : R.color.offline_black));
            boolean generic = rowTitle.generic();
            boolean showNumber = !pausedRow && !generic && !hasOwnEpisodePrefix(rowTitle);
            number.setVisibility(showNumber ? View.VISIBLE : View.GONE);
            number.setText(!showNumber ? "" : rowTitle.number() >= 0
                    ? String.format(Locale.getDefault(), "%02d", rowTitle.number()) : "•");

            String heading = generic ? getString(R.string.series_episode_number, rowTitle.number()) : rowTitle.text();
            if (pausedRow && generic && label.length() > 0) {
                SpannableStringBuilder firstLine = new SpannableStringBuilder(
                        getString(R.string.downloads_progress, heading, label.toString()));
                firstLine.setSpan(new ForegroundColorSpan(ContextCompat.getColor(
                                SeriesEpisodesActivity.this, R.color.offline_secondary)),
                        firstLine.length() - label.length(), firstLine.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                title.setText(firstLine);
                status.setVisibility(size == null || size.length() == 0 ? View.GONE : View.VISIBLE);
                status.setText(size);
            } else {
                title.setText(heading);
                status.setVisibility(View.VISIBLE);
                status.setText(join(label, size));
            }
            bindEpisodeSpeed(row, episode, record, stats.groupPaused);
            boolean playable = record != null && record.state == Download.STATE_COMPLETED;
            OfflineWatchHistory.Progress watched = playable && downloads != null
                    ? downloads.watchHistory().get(episode.id()) : null;
            watch.setVisibility(watched != null ? View.VISIBLE : View.GONE);
            watch.setText(watched == null ? null : watched.label(SeriesEpisodesActivity.this));

            boolean showProgress = record != null && record.state != Download.STATE_COMPLETED
                    && record.getPercentDownloaded() != C.PERCENTAGE_UNSET
                    && (record.getPercentDownloaded() > 0 || record.state == Download.STATE_DOWNLOADING);
            progress.setVisibility(showProgress ? View.VISIBLE : View.GONE);
            if (showProgress) {
                progress.setProgressCompat(Math.round(record.getPercentDownloaded()), false);
                progress.setIndicatorColor(ContextCompat.getColor(SeriesEpisodesActivity.this,
                        record.state == Download.STATE_STOPPED
                                ? R.color.offline_secondary : R.color.offline_red));
            }

            EpisodeAction episodeAction = episodeAction(record, episode, stats.groupPaused, stats.preparing);
            if (pausedRow || episodeAction == EpisodeAction.NONE) {
                action.setVisibility(View.GONE);
                action.setOnClickListener(null);
            } else {
                action.setVisibility(View.VISIBLE);
                action.setImageResource(episodeAction.icon);
                action.setContentDescription(getString(watched == null ? episodeAction.label : watched.playLabel()));
                action.setOnClickListener(view -> onEpisodeAction(episodeAction, episode.id()));
            }

            if (pausedActionsView != null) {
                pausedActionsView.setVisibility(pausedActions ? View.VISIBLE : View.GONE);
            }
            if (resumeButton != null) {
                if (pausedActions) {
                    resumeButton.setContentDescription(getString(R.string.downloads_action_resume_download));
                    resumeButton.setOnClickListener(view ->
                            onEpisodeAction(EpisodeAction.RESUME, episode.id()));
                } else {
                    resumeButton.setOnClickListener(null);
                }
            }
            if (restartButton != null) {
                if (pausedActions) {
                    String currentGroupId = group.id();
                    restartButton.setContentDescription(getString(R.string.downloads_action_restart_download));
                    restartButton.setOnClickListener(view -> confirmRestartEpisode(currentGroupId, episode));
                } else {
                    restartButton.setContentDescription(null);
                    restartButton.setOnClickListener(null);
                }
            }

            boolean deletable = downloads != null && (record == null
                    || record.state != Download.STATE_REMOVING && record.state != Download.STATE_RESTARTING);
            delete.setVisibility(deletable ? View.VISIBLE : View.GONE);
            delete.setOnClickListener(deletable ? view -> confirmDeleteEpisode(episode, record) : null);

            row.setClickable(playable);
            row.setFocusable(playable);
            row.setOnClickListener(playable
                    ? view -> OfflinePlayerActivity.start(SeriesEpisodesActivity.this, record.request.id) : null);
            return row;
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
    }

    private enum GroupAction {
        NONE, PAUSE, RESUME
    }

    private enum EpisodeAction {
        NONE(0, 0),
        PLAY(R.string.downloads_video_play, R.drawable.offline_ic_play),
        PAUSE(R.string.downloads_action_pause, R.drawable.offline_ic_pause),
        RESUME(R.string.downloads_action_resume_download, R.drawable.offline_ic_play),
        RETRY(R.string.downloads_action_retry, R.drawable.offline_ic_retry),
        RESTORE(R.string.series_ready_retry, R.drawable.offline_ic_retry);

        private final int label;
        private final int icon;

        EpisodeAction(int label, int icon) {
            this.label = label;
            this.icon = icon;
        }
    }

}
