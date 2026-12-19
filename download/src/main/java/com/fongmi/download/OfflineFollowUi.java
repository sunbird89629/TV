package com.fongmi.download;

import android.content.Context;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.exoplayer.offline.Download;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Shared text and status helpers for the follow screens and dialogs. */
final class OfflineFollowUi {

    private OfflineFollowUi() {
    }

    static String frequencyLabel(Context context, int hours) {
        int res = switch (OfflineFollowRules.normalizeFrequency(hours)) {
            case 12 -> R.string.offline_follow_freq_12h;
            case 24 -> R.string.offline_follow_freq_24h;
            default -> R.string.offline_follow_freq_6h;
        };
        return context.getString(res);
    }

    static String lineLabel(Context context, OfflineFollowStore.Follow follow) {
        String line = follow.lineLabel();
        return line == null || line.isEmpty() ? context.getString(R.string.offline_follow_default_line) : line;
    }

    static String qualityLabel(Context context, OfflineFollowStore.Follow follow) {
        String quality = follow.qualityName();
        return quality == null || quality.isEmpty() ? context.getString(R.string.offline_follow_default_quality) : quality;
    }

    static String displayTitle(Context context, String title) {
        return title == null || title.trim().isEmpty()
                ? context.getString(R.string.offline_follow_unknown_title) : title.trim();
    }

    static String latestName(Context context, @Nullable String latestName) {
        return latestName == null || latestName.trim().isEmpty() ? "…" : latestName.trim();
    }

    static String subtitle(Context context, String title, @Nullable String latestName, String lineLabel) {
        String latest = latestName(context, latestName);
        String line = lineLabel == null || lineLabel.isEmpty()
                ? context.getString(R.string.offline_follow_default_line) : lineLabel;
        return context.getString(R.string.offline_follow_subtitle,
                displayTitle(context, title), latest, line);
    }

    static String latestName(OfflineFollowCandidate candidate) {
        List<OfflineFollowRules.Episode> episodes = new ArrayList<>();
        for (OfflineFollowCandidate.Episode episode : candidate.episodes()) {
            DownloadTarget target = episode.target();
            episodes.add(new OfflineFollowRules.Episode(target.getEpisodeKey(), target.getEpisodeName()));
        }
        return OfflineFollowRules.latestName(episodes);
    }

    static List<OfflineFollowRules.AddedState> addedStates(Context context,
                                                           OfflineFollowStore.Follow follow,
                                                           Map<String, Download> recordsById,
                                                           @Nullable OfflineSeriesStore series) {
        Map<String, OfflineSeriesStore.State> storeStates = seriesStates(series, follow.id());
        List<OfflineFollowRules.AddedState> result = new ArrayList<>();
        for (OfflineFollowStore.AddedEpisode added : follow.lastAdded()) {
            String id = added.id();
            if (series != null && series.isRemoved(follow.id(), id)) {
                result.add(new OfflineFollowRules.AddedState(id, added.name(),
                        OfflineFollowRules.DownloadState.COMPLETED, 100f));
                continue;
            }
            Download record = recordsById == null ? null : recordsById.get(id);
            if (record != null) {
                result.add(fromRecord(id, added.name(), record));
                continue;
            }
            OfflineSeriesStore.State state = storeStates.get(id);
            result.add(new OfflineFollowRules.AddedState(id, added.name(),
                    fromStoreState(state), 0f));
        }
        return result;
    }

    static OfflineFollowRules.Status status(Context context, OfflineFollowStore.Follow follow,
                                           Map<String, Download> recordsById,
                                           @Nullable OfflineSeriesStore series) {
        return OfflineFollowRules.status(follow,
                addedStates(context, follow, recordsById, series));
    }

    static String statusTitle(Context context, OfflineFollowStore.Follow follow,
                              OfflineFollowRules.Status status) {
        String latest = latestName(context, follow.latestName());
        return switch (status.kind()) {
            case DOWNLOADING -> context.getString(R.string.offline_follow_status_downloading,
                    latest, status.episodeName(), status.percent());
            case UP_TO_DATE -> context.getString(R.string.offline_follow_status_latest, latest);
            case PAUSED -> context.getString(R.string.offline_follow_status_paused, latest);
            case FAILED -> context.getString(R.string.offline_follow_status_failed);
            case DOWNLOAD_FAILED -> context.getString(R.string.offline_follow_status_download_failed,
                    status.episodeName());
        };
    }

    static String rowStatus(Context context, OfflineFollowStore.Follow follow,
                            OfflineFollowRules.Status status) {
        String latest = latestName(context, follow.latestName());
        return switch (status.kind()) {
            case DOWNLOADING -> context.getString(R.string.offline_follow_row_downloading,
                    status.episodeName(), status.percent());
            case UP_TO_DATE -> status.lastAddedName() == null || status.lastAddedName().isEmpty()
                    ? context.getString(R.string.offline_follow_row_latest_plain)
                    : context.getString(R.string.offline_follow_row_latest_added, status.lastAddedName());
            case PAUSED -> context.getString(R.string.offline_follow_row_paused, latest);
            case FAILED -> context.getString(R.string.offline_follow_row_failed);
            case DOWNLOAD_FAILED -> context.getString(R.string.offline_follow_row_download_failed,
                    status.episodeName());
        };
    }

    static boolean isFailure(OfflineFollowRules.Status status) {
        return status.kind() == OfflineFollowRules.Kind.FAILED
                || status.kind() == OfflineFollowRules.Kind.DOWNLOAD_FAILED;
    }

    static String rowMeta(Context context, OfflineFollowStore.Follow follow, long now) {
        String frequency = frequencyLabel(context, follow.frequencyHours());
        if (follow.lastError() != null) {
            long success = follow.lastSuccessAt() > 0 ? follow.lastSuccessAt() : follow.createdAt();
            return context.getString(R.string.offline_follow_row_meta_last_success,
                    frequency, relativeTime(context, success, now));
        }
        long checked = follow.lastCheckAt() > 0 ? follow.lastCheckAt() : follow.createdAt();
        return context.getString(R.string.offline_follow_row_meta,
                frequency, relativeTime(context, checked, now));
    }

    static String manageMeta(Context context, OfflineFollowStore.Follow follow, long now) {
        if (follow.lastError() != null) {
            long success = follow.lastSuccessAt() > 0 ? follow.lastSuccessAt() : follow.createdAt();
            return context.getString(R.string.offline_follow_manage_meta_failed,
                    relativeTime(context, success, now));
        }
        if (!follow.autoCheck()) {
            return context.getString(R.string.offline_follow_manage_meta_auto_off);
        }
        long checked = follow.lastCheckAt() > 0 ? follow.lastCheckAt() : follow.createdAt();
        long next = Math.max(now, OfflineFollowRules.nextCheckAt(follow));
        return context.getString(R.string.offline_follow_manage_meta_next,
                relativeTime(context, checked, now), nextRelative(context, next, now));
    }

    static String relativeTime(Context context, long millis, long now) {
        if (millis <= 0) return context.getString(R.string.offline_follow_never_checked);
        long diff = Math.max(0, now - millis);
        if (diff < 60_000L) return context.getString(R.string.offline_follow_time_now);
        if (diff < 3_600_000L) {
            return context.getString(R.string.offline_follow_time_minutes, Math.max(1, diff / 60_000L));
        }
        if (diff < 86_400_000L) {
            return context.getString(R.string.offline_follow_time_hours, Math.max(1, diff / 3_600_000L));
        }
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(millis);
        Calendar current = Calendar.getInstance();
        current.setTimeInMillis(now);
        String clock = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(millis));
        boolean sameYear = then.get(Calendar.YEAR) == current.get(Calendar.YEAR);
        int thenDay = then.get(Calendar.DAY_OF_YEAR);
        int currentDay = current.get(Calendar.DAY_OF_YEAR);
        if (sameYear && currentDay - thenDay == 1) {
            return context.getString(R.string.offline_follow_time_yesterday, clock);
        }
        return context.getString(R.string.offline_follow_time_date,
                then.get(Calendar.MONTH) + 1, then.get(Calendar.DAY_OF_MONTH), clock);
    }

    static String nextRelative(Context context, long nextAt, long now) {
        long remaining = Math.max(60_000L, nextAt - now);
        if (remaining < 3_600_000L) {
            long minutes = Math.max(1, remaining / 60_000L);
            return context.getString(R.string.offline_follow_next_minutes, minutes);
        }
        long hours = Math.max(1, remaining / 3_600_000L);
        return context.getString(R.string.offline_follow_next_hours, hours);
    }

    static String toastForOutcome(Context context, OfflineFollowChecker.Outcome outcome) {
        String title = displayTitle(context, outcome.title());
        return switch (outcome.result()) {
            case UP_TO_DATE -> context.getString(R.string.offline_follow_toast_checked_latest, title);
            case ADDED -> context.getString(R.string.offline_follow_toast_checked_added,
                    title, outcome.added());
            case FAILED -> context.getString(R.string.offline_follow_toast_checked_failed, title);
            case ALREADY_CHECKING, NOT_FOLLOWING -> "";
        };
    }

    private static Map<String, OfflineSeriesStore.State> seriesStates(@Nullable OfflineSeriesStore series,
                                                                       String groupId) {
        Map<String, OfflineSeriesStore.State> result = new HashMap<>();
        if (series == null) return result;
        try {
            for (OfflineSeriesStore.Series group : series.list()) {
                if (!group.id().equals(groupId)) continue;
                for (OfflineSeriesStore.Episode episode : group.episodes()) {
                    result.put(episode.id(), episode.state());
                }
                break;
            }
        } catch (RuntimeException ignored) {
            // Status falls back to pending.
        }
        return result;
    }

    private static OfflineFollowRules.AddedState fromRecord(String id, String name, Download record) {
        float percent = record.getPercentDownloaded();
        if (percent == C.PERCENTAGE_UNSET || !Float.isFinite(percent)) percent = 0f;
        OfflineFollowRules.DownloadState state = switch (record.state) {
            case Download.STATE_COMPLETED -> OfflineFollowRules.DownloadState.COMPLETED;
            case Download.STATE_DOWNLOADING -> OfflineFollowRules.DownloadState.ACTIVE;
            case Download.STATE_RESTARTING -> OfflineFollowRules.DownloadState.ACTIVE;
            case Download.STATE_QUEUED -> OfflineFollowRules.DownloadState.PENDING;
            case Download.STATE_STOPPED -> OfflineFollowRules.DownloadState.PAUSED;
            case Download.STATE_FAILED -> OfflineFollowRules.DownloadState.FAILED;
            default -> OfflineFollowRules.DownloadState.PENDING;
        };
        return new OfflineFollowRules.AddedState(id, name, state, percent);
    }

    private static OfflineFollowRules.DownloadState fromStoreState(@Nullable OfflineSeriesStore.State state) {
        if (state == null) return OfflineFollowRules.DownloadState.PENDING;
        return switch (state) {
            case FAILED -> OfflineFollowRules.DownloadState.FAILED;
            case SKIPPED -> OfflineFollowRules.DownloadState.SKIPPED;
            case PENDING, QUEUED -> OfflineFollowRules.DownloadState.PENDING;
        };
    }
}
