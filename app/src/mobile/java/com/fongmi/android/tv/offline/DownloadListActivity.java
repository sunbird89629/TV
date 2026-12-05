package com.fongmi.android.tv.offline;

import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.media3.common.C;
import androidx.media3.exoplayer.offline.Download;
import androidx.media3.exoplayer.offline.DownloadCursor;
import androidx.media3.exoplayer.offline.DownloadManager;

import com.fongmi.android.tv.R;
import com.google.android.flexbox.FlexboxLayout;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.textview.MaterialTextView;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline downloads: one expandable card per series plus a single-episode card for records that
 * were never grouped.
 *
 * <p>Each series card is a summary of the store's published grouping: title, line/quality, how
 * many episodes are complete, a completion bar and one chip per non-zero state. The failed chip
 * switches the card into a failed-only filter (and back), while the card separately exposes a
 * pause/resume action, a retry action for true failures and a restore action for approved
 * episodes that never reached media3. A record whose exact id is already part of a group is
 * never shown twice.</p>
 *
 * <p>Whole-series pause/resume and retry/restore state come from the series download controller
 * ({@link OfflineSeriesDownloads}); a single-episode pause/resume goes through the media3 record
 * directly so a one-episode group is never turned into a whole-group pause. Ungrouped legacy
 * records pass their own request id as the group id.</p>
 */
public final class DownloadListActivity extends AppCompatActivity implements DownloadManager.Listener {

    private static final Pattern EXPLICIT_NUMBER = Pattern.compile("第\\s*(\\d{1,4})\\s*[集话話期回]");
    private static final Pattern MARKED_NUMBER = Pattern.compile("(?i)\\b(?:episode|ep|e)\\.?\\s*(\\d{1,4})\\b");
    private static final Pattern BARE_NUMBER = Pattern.compile("(?<!\\d)(\\d{1,3})(?!\\d)");

    private static final int CHIP_NORMAL = 0;
    private static final int CHIP_WARNING = 1;
    private static final int CHIP_MUTED = 2;
    private static final int CHIP_FILTER = 3;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final Runnable progress = this::updateProgress;
    /** Series whose episode list is open. Everything starts collapsed on the first screen. */
    private final Set<String> expandedSeries = new HashSet<>();
    /** Series currently showing only their true failed episodes. */
    private final Set<String> failedFilters = new HashSet<>();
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
        MaterialToolbar toolbar = findViewById(R.id.download_toolbar);
        toolbar.setTitle(R.string.downloads_title);
        toolbar.setNavigationIcon(R.drawable.ic_control_back);
        tintNavigationIcon(toolbar);
        toolbar.setNavigationContentDescription(R.string.downloads_back);
        toolbar.setNavigationOnClickListener(view -> finish());
        list = findViewById(R.id.download_list);
        empty = findViewById(R.id.download_empty);
        adapter = new RowAdapter();
        list.setAdapter(adapter);
        list.setEmptyView(empty);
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

    /**
     * The back arrow is a vector with a hard-coded white tint, and this theme is DayNight. Tint
     * the drawable itself so light mode gets an on-surface arrow regardless of the toolbar type.
     */
    private void tintNavigationIcon(MaterialToolbar toolbar) {
        Drawable icon = toolbar.getNavigationIcon();
        if (icon == null) return;
        Drawable tinted = icon.mutate();
        tinted.setTint(MaterialColors.getColor(toolbar, com.google.android.material.R.attr.colorOnSurface));
        toolbar.setNavigationIcon(tinted);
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
            for (Download record : records) {
                if (record.request != null) byId.put(record.request.id, record);
            }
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
     * Lists unfinished cards before completed cards, newest submission first in each section.
     * Episodes appear below their card in episode order.
     */
    private void renderRows() {
        if (adapter == null) return;
        List<OfflineSeriesStore.Series> groups;
        try {
            groups = series == null ? Collections.emptyList() : series.list();
        } catch (RuntimeException ignored) {
            groups = Collections.emptyList();
        }
        Set<String> groupedIds = new HashSet<>();
        for (OfflineSeriesStore.Series group : groups) {
            for (OfflineSeriesStore.Episode episode : group.episodes()) groupedIds.add(episode.id());
        }

        List<GroupRow> groupRows = new ArrayList<>(groups.size());
        Set<String> presentGroups = new HashSet<>();
        for (OfflineSeriesStore.Series group : groups) {
            if (group.episodes().isEmpty()) continue;
            GroupStats stats = stats(group);
            // A group whose episodes were all deleted leaves no card and no filter behind.
            if (stats.total == 0) continue;
            presentGroups.add(group.id());
            if (stats.failed == 0) failedFilters.remove(group.id());
            groupRows.add(new GroupRow(group, stats, orderedEpisodes(group), submissionTime(group)));
        }
        failedFilters.retainAll(presentGroups);

        List<CardRow> pending = new ArrayList<>();
        List<CardRow> finished = new ArrayList<>();
        for (GroupRow row : groupRows) {
            (row.stats().hasWork() ? pending : finished).add(row);
        }
        for (Download record : records) {
            if (record.request == null || groupedIds.contains(record.request.id)) continue;
            RecordRow row = new RecordRow(record);
            (record.state == Download.STATE_COMPLETED ? finished : pending).add(row);
        }

        Comparator<CardRow> newestFirst = Comparator.comparingLong(CardRow::submittedAt).reversed();
        pending.sort(newestFirst);
        finished.sort(newestFirst);
        List<Row> rows = new ArrayList<>(pending.size() + finished.size() + 16);
        appendCards(rows, pending);
        appendCards(rows, finished);

        String anchor = null;
        int top = 0;
        if (list.getChildCount() > 0) {
            int first = list.getFirstVisiblePosition();
            Row visibleRow = adapter.getItem(first);
            if (visibleRow != null) {
                anchor = visibleRow.key();
                top = list.getChildAt(0).getTop();
            }
        }
        adapter.submit(rows);
        if (anchor != null) {
            int index = adapter.indexOf(anchor);
            if (index >= 0) list.setSelectionFromTop(index, top);
        }
    }

    private long submissionTime(OfflineSeriesStore.Series group) {
        if (group.submittedAt() > 0) return group.submittedAt();
        // Older groups have no timestamp. Use the first known download start in that group.
        long firstStart = 0;
        for (OfflineSeriesStore.Episode episode : group.episodes()) {
            Download record = recordsById.get(episode.id());
            if (record == null || record.startTimeMs <= 0) continue;
            firstStart = firstStart == 0 ? record.startTimeMs : Math.min(firstStart, record.startTimeMs);
        }
        return firstStart;
    }

    private void appendCards(List<Row> rows, List<CardRow> cards) {
        for (CardRow card : cards) {
            rows.add(card);
            if (!(card instanceof GroupRow group)) continue;
            boolean filtered = failedFilters.contains(group.series().id());
            if (!filtered && !expandedSeries.contains(group.series().id())) continue;
            for (OfflineSeriesStore.Episode episode : group.orderedEpisodes()) {
                if (filtered && !failedEpisode(group.series().id(), episode)) continue;
                rows.add(new EpisodeRow(group, episode));
            }
        }
    }

    private GroupStats stats(OfflineSeriesStore.Series group) {
        int completed = 0;
        int active = 0;
        int queued = 0;
        int paused = 0;
        int failed = 0;
        int skipped = 0;
        int restorable = 0;
        int removing = 0;
        int restarting = 0;
        boolean groupPaused = group.paused();
        List<OfflineSeriesStore.Episode> episodes = visibleEpisodes(group);
        for (OfflineSeriesStore.Episode episode : episodes) {
            Download record = recordsById.get(episode.id());
            if (record == null) {
                switch (episode.state()) {
                    case FAILED -> failed++;
                    case SKIPPED -> skipped++;
                    // Approved but never enqueued: not a failure, offered as its own restore entry.
                    case PENDING -> {
                        if (groupPaused) paused++;
                        else restorable++;
                    }
                    // QUEUED without a record is not a real queued download and the retry API
                    // does not re-add it; do not advertise a restore action for it.
                    case QUEUED -> { }
                }
                continue;
            }
            // A stored SKIPPED decision is terminal and outranks a stale media3 failure.
            if (record.state == Download.STATE_FAILED && episode.state() == OfflineSeriesStore.State.SKIPPED) {
                skipped++;
                continue;
            }
            switch (record.state) {
                case Download.STATE_COMPLETED -> completed++;
                case Download.STATE_DOWNLOADING -> active++;
                case Download.STATE_STOPPED -> paused++;
                case Download.STATE_FAILED -> failed++;
                case Download.STATE_REMOVING -> removing++;
                case Download.STATE_RESTARTING -> restarting++;
                default -> queued++;
            }
        }
        return new GroupStats(episodes.size(), completed, active, queued, paused, failed,
                skipped, restorable, removing, restarting, groupPaused, isPreparing(group.id()));
    }

    /** Episodes the store still owns for this group; deleted tombstones are not listed. */
    private List<OfflineSeriesStore.Episode> visibleEpisodes(OfflineSeriesStore.Series group) {
        List<OfflineSeriesStore.Episode> episodes = new ArrayList<>(group.episodes().size());
        for (OfflineSeriesStore.Episode episode : group.episodes()) {
            if (!removed(group.id(), episode.id())) episodes.add(episode);
        }
        return episodes;
    }

    /**
     * A deleted episode is a tombstone in the pending store and in the group store. The group list
     * may still contain it until the business layer filters tombstones, so the card skips it here
     * instead of counting it as failed, missing or restorable. The pending-store flag is the cheap
     * same-thread check; the group-store fallback only runs when the manager is unavailable.
     */
    private boolean removed(String groupId, String episodeId) {
        try {
            if (downloads != null) return downloads.isRemoved(episodeId);
            return series != null && series.isRemoved(groupId, episodeId);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean failedEpisode(String groupId, OfflineSeriesStore.Episode episode) {
        if (removed(groupId, episode.id())) return false;
        if (episode.state() == OfflineSeriesStore.State.SKIPPED) return false;
        Download record = recordsById.get(episode.id());
        if (record != null) return record.state == Download.STATE_FAILED;
        return episode.state() == OfflineSeriesStore.State.FAILED;
    }

    private boolean isPreparing(String groupId) {
        return OfflineSeriesDownloads.isPreparing(groupId);
    }

    /**
     * Natural episode order while keeping the order the series supplied. Only episodes that carry
     * a recognizable index are reordered, and they are written back into the same slots, so a
     * special or unnumbered entry never moves and an individually submitted episode still lands
     * next to its neighbours.
     */
    private List<OfflineSeriesStore.Episode> orderedEpisodes(OfflineSeriesStore.Series group) {
        List<OfflineSeriesStore.Episode> episodes = new ArrayList<>(visibleEpisodes(group));
        List<Integer> slots = new ArrayList<>();
        List<NumberedEpisode> numbered = new ArrayList<>();
        for (int index = 0; index < episodes.size(); index++) {
            OfflineSeriesStore.Episode episode = episodes.get(index);
            int number = episodeNumber(episodeName(group, episode));
            if (number < 0) continue;
            slots.add(index);
            numbered.add(new NumberedEpisode(number, episode));
        }
        if (numbered.size() < 2) return episodes;
        // Sort only the numbered episodes and write them back into their own slots. A special or
        // otherwise unnumbered entry keeps the position the source gave it, and an episode that
        // was submitted on its own no longer sits at the front just because it was saved last.
        numbered.sort(Comparator.comparingInt(NumberedEpisode::number));
        for (int index = 0; index < slots.size(); index++) {
            episodes.set(slots.get(index), numbered.get(index).episode());
        }
        return episodes;
    }

    private static int episodeNumber(String title) {
        if (title == null) return -1;
        int number = firstNumber(EXPLICIT_NUMBER, title);
        if (number >= 0) return number;
        number = firstNumber(MARKED_NUMBER, title);
        if (number >= 0) return number;
        Matcher matcher = BARE_NUMBER.matcher(title);
        int last = -1;
        while (matcher.find()) {
            int value = parseNumber(matcher.group(1));
            if (value >= 0) last = value;
        }
        return last;
    }

    private static int firstNumber(Pattern pattern, String title) {
        Matcher matcher = pattern.matcher(title);
        return matcher.find() ? parseNumber(matcher.group(1)) : -1;
    }

    private static int parseNumber(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private boolean isExpanded(String id) {
        return failedFilters.contains(id) || expandedSeries.contains(id);
    }

    private void toggleSeries(String id) {
        if (failedFilters.remove(id)) {
            // Leaving the failed filter keeps the group open with every episode in natural order.
            expandedSeries.add(id);
        } else if (!expandedSeries.remove(id)) {
            expandedSeries.add(id);
        }
        renderRows();
    }

    private void toggleFailedFilter(String id) {
        if (!failedFilters.remove(id)) {
            failedFilters.add(id);
            expandedSeries.add(id);
        }
        renderRows();
    }

    private void clearFailedFilter(String id) {
        if (failedFilters.remove(id)) renderRows();
    }

    private void onGroupPauseResume(GroupRow row) {
        GroupAction action = groupAction(row.stats());
        if (action == GroupAction.NONE) return;
        String groupId = row.series().id();
        List<String> ids = allGroupIds(row.series());
        if (action == GroupAction.PAUSE) OfflineSeriesDownloads.pause(this, groupId, ids);
        else OfflineSeriesDownloads.resume(this, groupId, ids);
        renderRows();
    }

    private void onGroupRetry(GroupRow row) {
        retryEpisodes(row.series().id(), retryIds(row.series()));
    }

    private void onGroupRestore(GroupRow row) {
        retryEpisodes(row.series().id(), restoreIds(row.series()));
    }

    private void onEpisodeAction(EpisodeAction action, String groupId, String episodeId) {
        switch (action) {
            case PAUSE -> OfflineSeriesDownloads.pauseEpisode(this, groupId, episodeId);
            case RESUME -> OfflineSeriesDownloads.resumeEpisode(this, groupId, episodeId);
            case RETRY, RESTORE -> {
                retryEpisodes(groupId, Collections.singletonList(episodeId));
                return;
            }
            default -> {
                return;
            }
        }
        renderRows();
    }

    /**
     * Retries only what can actually be retried: a media3 failed record, or a store-only failure
     * with original source context. Store-only approved entries (restore) take the same path, but
     * an entry without context shows the existing return-to-player hint instead of failing
     * silently.
     */
    private void retryEpisodes(String groupId, List<String> episodeIds) {
        if (episodeIds.isEmpty()) return;
        if (downloads == null) {
            // Without the download manager the recovery cannot start; use the existing hint
            // instead of accepting the action and doing nothing.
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
        renderRows();
    }

    private boolean canResolve(String groupId, String episodeId) {
        try {
            return OfflineSeriesDownloads.canResolve(this, groupId, episodeId);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void updateProgress() {
        if (!visible) return;
        if (adapter != null) {
            if (seriesStateChanged()) renderRows();
            else if (hasActiveDownload()) adapter.notifyDataSetChanged();
        }
        main.postDelayed(progress, 1000);
    }

    /**
     * A preparation worker removes its {@code PREPARING} entry in a finally block without a store
     * or media3 callback, so the card would otherwise keep the "preparing" chip and hide the
     * restore action. Poll just that flag on the existing one-second UI tick; pause changes already
     * notify through the store or media3 listener. A change re-renders the rows, which also
     * re-binds the filter chips and action buttons.
     */
    private boolean seriesStateChanged() {
        for (int index = 0; index < adapter.getCount(); index++) {
            if (!(adapter.getItem(index) instanceof GroupRow group)) continue;
            String id = group.series().id();
            if (isPreparing(id) != group.stats().preparing) return true;
            if (failedFilters.contains(id) && group.stats().failed == 0) return true;
        }
        return false;
    }

    private boolean hasActiveDownload() {
        if (downloads == null) return false;
        return downloads.manager().getCurrentDownloads().stream()
                .anyMatch(download -> download.state == Download.STATE_DOWNLOADING);
    }

    private void confirmDelete(String id, CharSequence title) {
        new MaterialAlertDialogBuilder(this)
                .setMessage(getString(R.string.downloads_confirm_remove, title))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.downloads_action_remove, (dialog, which) -> downloads.remove(id))
                .show();
    }

    /** Store-only rows may still have data or gain it while the dialog is open, so do not deny it. */
    private void confirmStoreOnlyDelete(String groupId, String id, CharSequence title) {
        if (downloads == null) return;
        new MaterialAlertDialogBuilder(this)
                .setMessage(getString(R.string.downloads_confirm_remove_store_entry, title))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.downloads_action_remove, (dialog, which) -> {
                    if (downloads == null) return;
                    // The row may be stale. Only delete an id this group still owns; a changed
                    // group or a tombstoned entry must not remove some other card's episode.
                    if (!groupContains(groupId, id)) {
                        renderRows();
                        return;
                    }
                    downloads.remove(id);
                    // A store-only id has no media3 record, so no manager callback will repaint it.
                    renderRows();
                })
                .show();
    }

    private boolean groupContains(String groupId, String episodeId) {
        if (series == null || groupId == null || episodeId == null) return false;
        try {
            for (OfflineSeriesStore.Series current : series.list()) {
                if (!groupId.equals(current.id())) continue;
                for (OfflineSeriesStore.Episode episode : current.episodes()) {
                    if (episodeId.equals(episode.id())) return !removed(groupId, episodeId);
                }
                return false;
            }
        } catch (RuntimeException ignored) {
            // No readable ownership proof means no deletion.
        }
        return false;
    }

    private void confirmDeleteGroup(GroupRow row) {
        if (downloads == null) return;
        List<String> ids = groupDeleteIds(row.series().id());
        if (ids.isEmpty()) return;
        new MaterialAlertDialogBuilder(this)
                .setMessage(getString(R.string.downloads_confirm_remove_group, ids.size(),
                        groupConfirmName(row.series())))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.downloads_action_remove_group,
                        (dialog, which) -> deleteGroup(row.series().id(), ids))
                .show();
    }

    private CharSequence groupConfirmName(OfflineSeriesStore.Series group) {
        String title = displayTitle(group);
        String labels = labels(group);
        return labels.isEmpty() ? title : getString(R.string.downloads_progress, title, labels);
    }

    /**
     * Deletes only what the confirmation counted and still belongs to this exact group. Episodes
     * appended after the dialog opened are intentionally not included.
     */
    private void deleteGroup(String groupId, List<String> confirmedIds) {
        if (downloads == null) return;
        Set<String> confirmed = new HashSet<>(confirmedIds);
        List<String> current = groupDeleteIds(groupId);
        current.retainAll(confirmed);
        if (!current.isEmpty()) downloads.removeAll(current);
        renderRows();
    }

    /**
     * Current, non-tombstoned members of one group. Looking the group up by its id keeps a bulk
     * delete inside that group instead of sweeping ids from a stale card or another card.
     */
    private List<String> groupDeleteIds(String groupId) {
        List<String> ids = new ArrayList<>();
        if (series == null || groupId == null) return ids;
        try {
            for (OfflineSeriesStore.Series current : series.list()) {
                if (!groupId.equals(current.id())) continue;
                for (OfflineSeriesStore.Episode episode : current.episodes()) {
                    if (!removed(groupId, episode.id())) ids.add(episode.id());
                }
                break;
            }
        } catch (RuntimeException ignored) {
            // Without a readable group index there is no safe ownership proof for a bulk delete.
            ids.clear();
        }
        return ids;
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

    private GroupAction groupAction(GroupStats stats) {
        // A durable group pause is the only case that offers a usable whole-group continue.
        if (stats.groupPaused) return GroupAction.RESUME;
        if (stats.preparing || stats.active > 0 || stats.queued > 0 || stats.restarting > 0) {
            return GroupAction.PAUSE;
        }
        // Individually paused episodes resume from their own row; the group has nothing to resume.
        return GroupAction.NONE;
    }

    private EpisodeAction episodeAction(@Nullable Download record, @Nullable OfflineSeriesStore.Episode episode,
                                        boolean groupPaused, boolean preparing) {
        // A paused series must not be bypassed by any per-episode action.
        if (groupPaused) return EpisodeAction.NONE;
        if (record == null) {
            if (episode == null) return EpisodeAction.NONE;
            return switch (episode.state()) {
                case FAILED -> EpisodeAction.RETRY;
                // An explicit unsupported/skip decision is terminal; it never offers retry.
                case SKIPPED -> EpisodeAction.NONE;
                // Approved but never enqueued: a separate restore entry, not a retry.
                case PENDING -> preparing ? EpisodeAction.NONE : EpisodeAction.RESTORE;
                // Not truly queued any more and not restoreable through the retry API.
                case QUEUED -> EpisodeAction.NONE;
            };
        }
        return switch (record.state) {
            case Download.STATE_COMPLETED -> EpisodeAction.NONE;
            case Download.STATE_STOPPED -> EpisodeAction.RESUME;
            case Download.STATE_FAILED -> episode != null && episode.state() == OfflineSeriesStore.State.SKIPPED
                    ? EpisodeAction.NONE : EpisodeAction.RETRY;
            case Download.STATE_REMOVING, Download.STATE_RESTARTING -> EpisodeAction.NONE;
            default -> EpisodeAction.PAUSE;
        };
    }

    /** Every current member, including tombstones, so pause/resume stays a whole-group action. */
    private List<String> allGroupIds(OfflineSeriesStore.Series group) {
        List<String> ids = new ArrayList<>(group.episodes().size());
        for (OfflineSeriesStore.Episode episode : group.episodes()) ids.add(episode.id());
        return ids;
    }

    /** True failures only: never a stored SKIPPED decision, never a deleted episode. */
    private List<String> retryIds(OfflineSeriesStore.Series group) {
        List<String> ids = new ArrayList<>();
        for (OfflineSeriesStore.Episode episode : visibleEpisodes(group)) {
            if (isFailed(episode, recordsById.get(episode.id()))) ids.add(episode.id());
        }
        return ids;
    }

    /** Approved episodes that never reached media3 and can be resolved again. */
    private List<String> restoreIds(OfflineSeriesStore.Series group) {
        List<String> ids = new ArrayList<>();
        for (OfflineSeriesStore.Episode episode : visibleEpisodes(group)) {
            if (recordsById.get(episode.id()) != null) continue;
            if (episode.state() == OfflineSeriesStore.State.PENDING) ids.add(episode.id());
        }
        return ids;
    }

    private static boolean isFailed(OfflineSeriesStore.Episode episode, @Nullable Download record) {
        if (episode.state() == OfflineSeriesStore.State.SKIPPED) return false;
        if (record != null) return record.state == Download.STATE_FAILED;
        return episode.state() == OfflineSeriesStore.State.FAILED;
    }

    private String labels(OfflineSeriesStore.Series group) {
        String line = group.line();
        String quality = group.quality();
        if (line == null || line.isEmpty()) return quality == null ? "" : quality;
        if (quality == null || quality.isEmpty()) return line;
        return getString(R.string.downloads_progress, line, quality);
    }

    private String displayTitle(OfflineSeriesStore.Series group) {
        String title = group.title();
        return title == null || title.trim().isEmpty() ? getString(R.string.series_default_title) : title;
    }

    private String episodeName(OfflineSeriesStore.Series group, OfflineSeriesStore.Episode episode) {
        String title = episode.title();
        if (title == null || title.trim().isEmpty()) return episode.id();
        return stripSeriesPrefix(group, title);
    }

    private CharSequence episodeTitle(OfflineSeriesStore.Series group, OfflineSeriesStore.Episode episode) {
        return getString(R.string.series_episode_title, episodeName(group, episode));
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

    /**
     * Label for one episode row. media3 wins for live states; an explicit terminal reason wins over
     * a stale media3 failure. A stored skip decision is terminal and is never presented as a
     * retryable failure.
     */
    private CharSequence episodeLabel(@Nullable OfflineSeriesStore.Episode episode, @Nullable Download record,
                                      boolean groupPaused, boolean preparing) {
        if (record == null) {
            if (episode == null) return "";
            if (groupPaused && episode.state() == OfflineSeriesStore.State.PENDING) {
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

    /**
     * Localizes one closed reason code. Unknown/future codes fall back to the existing plain label,
     * so a producer that adds a code before the UI can translate it still shows a stable state.
     */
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
        return getString(R.string.series_skip_with_reason, getString(R.string.series_skipped), getString(label));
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
                    ? R.string.downloads_waiting_network : R.string.downloads_queued;
        });
    }

    @Nullable
    private CharSequence percentText(Download record) {
        float percent = record.getPercentDownloaded();
        if (percent == C.PERCENTAGE_UNSET) return null;
        if (percent <= 0 && record.state != Download.STATE_DOWNLOADING && record.state != Download.STATE_STOPPED) {
            return null;
        }
        return NumberFormat.getPercentInstance().format(percent / 100d);
    }

    /**
     * Downloaded bytes are always shown when media3 reports them; the total is appended only when
     * the download actually knows its length. Unknown values are omitted instead of showing 0.
     */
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
        return detail == null || detail.length() == 0 ? label : getString(R.string.downloads_progress, label, detail);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private MaterialTextView addChip(FlexboxLayout container, CharSequence text, int style,
                                     @Nullable View.OnClickListener listener) {
        MaterialTextView chip = new MaterialTextView(this);
        chip.setText(text);
        chip.setTextSize(12);
        chip.setGravity(Gravity.CENTER);
        chip.setBackgroundResource(R.drawable.shape_track_role);
        chip.setPadding(dp(8), dp(4), dp(8), dp(4));
        chip.setMinHeight(dp(28));
        int background;
        int foreground;
        switch (style) {
            case CHIP_WARNING -> {
                background = MaterialColors.getColor(container, com.google.android.material.R.attr.colorErrorContainer);
                foreground = MaterialColors.getColor(container, com.google.android.material.R.attr.colorOnErrorContainer);
            }
            case CHIP_MUTED -> {
                // The cards themselves sit on colorSurfaceVariant, so a muted pill uses the
                // surface color to stay distinguishable from its card.
                background = MaterialColors.getColor(container, com.google.android.material.R.attr.colorSurface);
                foreground = MaterialColors.getColor(container, com.google.android.material.R.attr.colorOnSurfaceVariant);
            }
            case CHIP_FILTER -> {
                background = MaterialColors.getColor(container, androidx.appcompat.R.attr.colorError);
                foreground = MaterialColors.getColor(container, com.google.android.material.R.attr.colorOnError);
            }
            default -> {
                background = MaterialColors.getColor(container, com.google.android.material.R.attr.colorSecondaryContainer);
                foreground = MaterialColors.getColor(container, com.google.android.material.R.attr.colorOnSecondaryContainer);
            }
        }
        chip.setTextColor(foreground);
        chip.setBackgroundTintList(ColorStateList.valueOf(background));
        if (listener != null) {
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setOnClickListener(listener);
        }
        FlexboxLayout.LayoutParams params = new FlexboxLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, 0, dp(6), dp(4));
        container.addView(chip, params);
        return chip;
    }

    private CharSequence chipCount(int label, int count) {
        return getString(R.string.series_chip_count, getString(label), count);
    }

    private View bindGroup(View row, GroupRow item) {
        OfflineSeriesStore.Series group = item.series();
        GroupStats stats = item.stats();
        MaterialCardView card = row.findViewById(R.id.series_card);
        MaterialTextView title = row.findViewById(R.id.series_title);
        MaterialTextView meta = row.findViewById(R.id.series_meta);
        MaterialTextView completed = row.findViewById(R.id.series_completed);
        MaterialTextView marker = row.findViewById(R.id.series_marker);
        LinearProgressIndicator progressBar = row.findViewById(R.id.series_progress);
        FlexboxLayout chips = row.findViewById(R.id.series_chips);
        View actions = row.findViewById(R.id.series_actions);
        MaterialButton pauseButton = row.findViewById(R.id.series_action);
        MaterialButton retryButton = row.findViewById(R.id.series_retry);
        MaterialButton restoreButton = row.findViewById(R.id.series_restore);
        MaterialButton deleteButton = row.findViewById(R.id.series_delete);

        title.setText(displayTitle(group));
        String labels = labels(group);
        meta.setText(labels);
        meta.setVisibility(labels.isEmpty() ? View.GONE : View.VISIBLE);
        completed.setText(getString(R.string.series_completed_count, stats.completed, stats.total));
        progressBar.setMax(Math.max(1, stats.total));
        progressBar.setProgressCompat(stats.completed, false);
        marker.setText(isExpanded(group.id())
                ? R.string.series_marker_expanded : R.string.series_marker_collapsed);
        if (failedFilters.contains(group.id())) {
            card.setContentDescription(getString(R.string.series_filter_clear));
        } else {
            card.setContentDescription(getString(
                    expandedSeries.contains(group.id()) ? R.string.series_collapse : R.string.series_expand,
                    displayTitle(group)));
        }
        card.setOnClickListener(view -> toggleSeries(group.id()));

        bindChips(chips, item);
        GroupAction action = groupAction(stats);
        bindActionButton(pauseButton, action == GroupAction.NONE ? 0 : action.label,
                action == GroupAction.NONE ? null : view -> onGroupPauseResume(item));
        boolean retryVisible = stats.failed > 0 && !stats.groupPaused;
        bindActionButton(retryButton, retryVisible ? R.string.downloads_action_retry : 0,
                retryVisible ? view -> onGroupRetry(item) : null);
        boolean restoreVisible = stats.restorable > 0 && !stats.groupPaused && !stats.preparing;
        bindActionButton(restoreButton, restoreVisible ? R.string.series_ready_retry : 0,
                restoreVisible ? view -> onGroupRestore(item) : null);
        // A group made only of skipped or failed store entries has no pause/retry button, so its
        // delete action must not depend on the other actions being visible.
        boolean deleteVisible = downloads != null && stats.total > 0;
        bindActionButton(deleteButton, deleteVisible ? R.string.downloads_action_remove_group : 0,
                deleteVisible ? view -> confirmDeleteGroup(item) : null);
        actions.setVisibility(pauseButton.getVisibility() == View.VISIBLE
                || retryButton.getVisibility() == View.VISIBLE
                || restoreButton.getVisibility() == View.VISIBLE
                || deleteButton.getVisibility() == View.VISIBLE ? View.VISIBLE : View.GONE);
        return row;
    }

    private void bindActionButton(MaterialButton button, int label, @Nullable View.OnClickListener listener) {
        if (label == 0) {
            button.setVisibility(View.GONE);
            button.setOnClickListener(null);
            return;
        }
        button.setVisibility(View.VISIBLE);
        button.setText(label);
        button.setOnClickListener(listener);
    }

    private void bindChips(FlexboxLayout container, GroupRow item) {
        container.removeAllViews();
        OfflineSeriesStore.Series group = item.series();
        GroupStats stats = item.stats();
        boolean filtering = failedFilters.contains(group.id());
        if (stats.active > 0) addChip(container, chipCount(R.string.downloads_active, stats.active), CHIP_NORMAL, null);
        if (!stats.groupPaused && (stats.preparing || stats.restarting > 0)) {
            int preparing = stats.restorable + stats.restarting;
            addChip(container, preparing > 0
                    ? chipCount(R.string.series_state_preparing, preparing)
                    : getString(R.string.series_state_preparing), CHIP_NORMAL, null);
        }
        if (stats.queued > 0) {
            int queued = downloads != null && downloads.manager().isWaitingForRequirements()
                    ? R.string.downloads_waiting_network : R.string.downloads_queued;
            addChip(container, chipCount(queued, stats.queued), CHIP_NORMAL, null);
        }
        if (stats.paused > 0) addChip(container, chipCount(R.string.downloads_paused, stats.paused), CHIP_MUTED, null);
        if (stats.failed > 0) {
            MaterialTextView chip = addChip(container, chipCount(R.string.downloads_failed, stats.failed),
                    filtering ? CHIP_FILTER : CHIP_WARNING, view -> toggleFailedFilter(group.id()));
            chip.setContentDescription(getString(filtering
                    ? R.string.series_filter_active : R.string.series_failed_jump, displayTitle(group)));
        }
        if (filtering) {
            MaterialTextView clear = addChip(container, getString(R.string.series_filter_clear),
                    CHIP_NORMAL, view -> clearFailedFilter(group.id()));
            clear.setContentDescription(getString(R.string.series_filter_clear));
        }
        if (stats.skipped > 0) addChip(container, chipCount(R.string.series_skipped, stats.skipped), CHIP_MUTED, null);
        if (!stats.preparing && stats.restorable > 0) {
            addChip(container, chipCount(R.string.series_ready_retry, stats.restorable), CHIP_MUTED, null);
        }
        if (stats.removing > 0) addChip(container, chipCount(R.string.downloads_removing, stats.removing), CHIP_MUTED, null);
        container.setVisibility(container.getChildCount() == 0 ? View.GONE : View.VISIBLE);
    }

    private View bindEpisode(View row, EpisodeRow item) {
        GroupRow group = item.group();
        OfflineSeriesStore.Episode episode = item.episode();
        Download record = recordFor(episode.id());
        return bindEpisodeCard(row, group.series().id(), episodeTitle(group.series(), episode), episode, record,
                group.stats().groupPaused, group.stats().preparing, false);
    }

    private View bindRecord(View row, RecordRow item) {
        Download record = currentRecord(item.record());
        CharSequence title = downloads == null ? record.request.id : downloads.title(record.request);
        return bindEpisodeCard(row, record.request.id, title, null, record, false, false, true);
    }

    private View bindEpisodeCard(View row, String groupId, CharSequence title, @Nullable OfflineSeriesStore.Episode episode,
                                 @Nullable Download record, boolean groupPaused, boolean preparing, boolean standalone) {
        row.setPadding(dp(standalone ? 12 : 20), dp(2), dp(standalone ? 12 : 4), dp(2));
        MaterialCardView card = row.findViewById(R.id.episode_card);
        MaterialTextView titleView = row.findViewById(R.id.episode_title);
        MaterialTextView percentView = row.findViewById(R.id.episode_percent);
        LinearProgressIndicator progressBar = row.findViewById(R.id.episode_progress);
        MaterialTextView statusView = row.findViewById(R.id.episode_status);
        MaterialButton actionButton = row.findViewById(R.id.episode_action);
        MaterialButton deleteButton = row.findViewById(R.id.episode_delete);

        titleView.setText(title);
        statusView.setText(join(episodeLabel(episode, record, groupPaused, preparing),
                record == null ? null : sizeText(record)));

        CharSequence percent = record == null ? null : percentText(record);
        percentView.setText(percent);
        percentView.setVisibility(percent == null ? View.GONE : View.VISIBLE);

        // A zero-percent bar on a queued or failed row is noise; show it once bytes actually move.
        boolean showProgress = record != null && record.state != Download.STATE_COMPLETED
                && record.getPercentDownloaded() != C.PERCENTAGE_UNSET
                && (record.getPercentDownloaded() > 0 || record.state == Download.STATE_DOWNLOADING);
        progressBar.setVisibility(showProgress ? View.VISIBLE : View.GONE);
        if (showProgress) progressBar.setProgressCompat(Math.round(record.getPercentDownloaded()), false);

        EpisodeAction action = episodeAction(record, episode, groupPaused, preparing);
        if (action == EpisodeAction.NONE) {
            actionButton.setVisibility(View.GONE);
            actionButton.setOnClickListener(null);
        } else {
            actionButton.setVisibility(View.VISIBLE);
            actionButton.setText(action.label);
            String episodeId = episode != null ? episode.id() : record.request.id;
            actionButton.setOnClickListener(view -> onEpisodeAction(action, groupId, episodeId));
        }

        boolean deletable = downloads != null && (record == null
                ? episode != null
                : record.state != Download.STATE_REMOVING && record.state != Download.STATE_RESTARTING);
        if (deletable) {
            deleteButton.setVisibility(View.VISIBLE);
            if (record != null) {
                String id = record.request.id;
                CharSequence deleteTitle = downloads.title(record.request);
                deleteButton.setOnClickListener(view -> confirmDelete(id, deleteTitle));
            } else {
                // Skipped, failed, queued or approved-but-not-enqueued: remove the store entry
                // and its tombstone even when media3 never held a record or cache for it.
                String id = episode.id();
                CharSequence deleteTitle = title;
                deleteButton.setOnClickListener(view -> confirmStoreOnlyDelete(groupId, id, deleteTitle));
            }
        } else {
            deleteButton.setVisibility(View.GONE);
            deleteButton.setOnClickListener(null);
        }

        boolean playable = record != null && record.state == Download.STATE_COMPLETED;
        card.setOnClickListener(null);
        card.setClickable(playable);
        card.setFocusable(playable);
        if (playable) {
            String id = record.request.id;
            card.setOnClickListener(view -> OfflinePlayerActivity.start(this, id));
            card.setContentDescription(getString(R.string.series_play_episode, title));
        } else {
            card.setContentDescription(null);
        }
        return row;
    }

    private abstract static class Row {
        abstract String key();
    }

    private abstract static class CardRow extends Row {
        abstract long submittedAt();
    }

    private static final class GroupRow extends CardRow {
        private final OfflineSeriesStore.Series series;
        private final GroupStats stats;
        private final List<OfflineSeriesStore.Episode> orderedEpisodes;
        private final long submittedAt;

        private GroupRow(OfflineSeriesStore.Series series, GroupStats stats,
                         List<OfflineSeriesStore.Episode> orderedEpisodes, long submittedAt) {
            this.series = series;
            this.stats = stats;
            this.orderedEpisodes = orderedEpisodes;
            this.submittedAt = submittedAt;
        }

        @Override
        long submittedAt() {
            return submittedAt;
        }

        private OfflineSeriesStore.Series series() {
            return series;
        }

        private GroupStats stats() {
            return stats;
        }

        private List<OfflineSeriesStore.Episode> orderedEpisodes() {
            return orderedEpisodes;
        }

        @Override
        String key() {
            return "series:" + series.id();
        }
    }

    private static final class EpisodeRow extends Row {
        private final GroupRow group;
        private final OfflineSeriesStore.Episode episode;

        private EpisodeRow(GroupRow group, OfflineSeriesStore.Episode episode) {
            this.group = group;
            this.episode = episode;
        }

        private GroupRow group() {
            return group;
        }

        private OfflineSeriesStore.Episode episode() {
            return episode;
        }

        @Override
        String key() {
            return "episode:" + group.series().id() + "/" + episode.id();
        }
    }

    private static final class RecordRow extends CardRow {
        private final Download record;

        private RecordRow(Download record) {
            this.record = record;
        }

        @Override
        long submittedAt() {
            return record.startTimeMs;
        }

        private Download record() {
            return record;
        }

        @Override
        String key() {
            return "record:" + record.request.id;
        }
    }

    private static final class GroupStats {
        private final int total;
        private final int completed;
        private final int active;
        private final int queued;
        private final int paused;
        private final int failed;
        private final int skipped;
        private final int restorable;
        private final int removing;
        private final int restarting;
        private final boolean groupPaused;
        private final boolean preparing;

        private GroupStats(int total, int completed, int active, int queued, int paused, int failed,
                           int skipped, int restorable, int removing, int restarting, boolean groupPaused,
                           boolean preparing) {
            this.total = total;
            this.completed = completed;
            this.active = active;
            this.queued = queued;
            this.paused = paused;
            this.failed = failed;
            this.skipped = skipped;
            this.restorable = restorable;
            this.removing = removing;
            this.restarting = restarting;
            this.groupPaused = groupPaused;
            this.preparing = preparing;
        }

        private boolean hasWork() {
            return completed < total;
        }
    }

    private record NumberedEpisode(int number, OfflineSeriesStore.Episode episode) {
    }

    private enum GroupAction {
        NONE(0),
        PAUSE(R.string.downloads_action_pause),
        RESUME(R.string.downloads_action_resume);

        private final int label;

        GroupAction(int label) {
            this.label = label;
        }
    }

    private enum EpisodeAction {
        NONE(0),
        PAUSE(R.string.downloads_action_pause),
        RESUME(R.string.downloads_action_resume),
        RETRY(R.string.downloads_action_retry),
        RESTORE(R.string.series_ready_retry);

        private final int label;

        EpisodeAction(int label) {
            this.label = label;
        }
    }

    private final class RowAdapter extends BaseAdapter {

        private static final int TYPE_SERIES = 0;
        private static final int TYPE_EPISODE = 1;

        private final LayoutInflater inflater = LayoutInflater.from(DownloadListActivity.this);
        private List<Row> rows = Collections.emptyList();

        private void submit(List<Row> rows) {
            this.rows = rows == null ? Collections.emptyList() : List.copyOf(rows);
            notifyDataSetChanged();
        }

        private int indexOf(String key) {
            for (int index = 0; index < rows.size(); index++) {
                if (key.equals(rows.get(index).key())) return index;
            }
            return -1;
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
            return getItem(position) instanceof GroupRow ? TYPE_SERIES : TYPE_EPISODE;
        }

        @Override
        public View getView(int position, View recycled, ViewGroup parent) {
            Row item = getItem(position);
            if (item instanceof GroupRow group) {
                View row = recycled == null
                        ? inflater.inflate(R.layout.item_download_series, parent, false) : recycled;
                return bindGroup(row, group);
            }
            View row = recycled == null
                    ? inflater.inflate(R.layout.item_download_episode, parent, false) : recycled;
            if (item instanceof EpisodeRow episode) return bindEpisode(row, episode);
            if (item instanceof RecordRow record) return bindRecord(row, record);
            return row;
        }
    }
}
