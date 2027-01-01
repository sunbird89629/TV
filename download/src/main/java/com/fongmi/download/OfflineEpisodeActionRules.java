package com.fongmi.download;

/**
 * Pure per-episode action rules for the series download screen. No Android or media3 types belong
 * here so the primary action table and paused-episode eligibility stay deterministic in tests.
 */
public final class OfflineEpisodeActionRules {

    private OfflineEpisodeActionRules() {
    }

    /** Media3 download state collapsed to the states that change row actions. */
    public enum State {
        NONE, COMPLETED, DOWNLOADING, QUEUED, PAUSED, FAILED, REMOVING, RESTARTING
    }

    /** Stored series episode state; {@code NONE} means there is no stored row. */
    public enum EpisodeState {
        NONE, PENDING, QUEUED, FAILED, SKIPPED
    }

    public static boolean canRestart(State media, EpisodeState stored, boolean removed, boolean replacing) {
        if (removed || replacing || stored == EpisodeState.SKIPPED) return false;
        return switch (media) {
            case QUEUED, DOWNLOADING, PAUSED, FAILED -> true;
            case NONE -> stored != EpisodeState.NONE;
            default -> false;
        };
    }

    /** One row's primary action. Paused rows additionally expose resume and restart. */
    public enum Action {
        NONE, PLAY, PAUSE, RESUME, RETRY, RESTORE
    }

    /**
     * True for a row the UI shows as paused: an existing stopped record, or a stored pending
     * episode held by a whole-group pause that has not reached Media3 yet.
     */
    public static boolean isPausedRow(State record, EpisodeState episode, boolean groupPaused) {
        State media = record == null ? State.NONE : record;
        EpisodeState stored = episode == null ? EpisodeState.NONE : episode;
        if (media == State.PAUSED) return true;
        return media == State.NONE && groupPaused && stored == EpisodeState.PENDING;
    }

    /**
     * The existing primary action for every row. Paused rows stay actionable under a whole-group
     * pause; an individually released episode that is queued or downloading can be paused again,
     * while other non-paused rows keep their previous group-pause behavior.
     */
    public static Action primary(State record, EpisodeState episode, boolean groupPaused, boolean preparing) {
        State media = record == null ? State.NONE : record;
        EpisodeState stored = episode == null ? EpisodeState.NONE : episode;
        if (media == State.PAUSED) return Action.RESUME;
        if (media == State.NONE && groupPaused && stored == EpisodeState.PENDING) return Action.RESUME;
        if (groupPaused) {
            return media == State.DOWNLOADING || media == State.QUEUED
                    ? Action.PAUSE : Action.NONE;
        }
        if (media == State.NONE) {
            return switch (stored) {
                case FAILED -> Action.RETRY;
                case PENDING -> preparing ? Action.NONE : Action.RESTORE;
                default -> Action.NONE;
            };
        }
        return switch (media) {
            case COMPLETED -> Action.PLAY;
            case PAUSED -> Action.RESUME;
            case FAILED -> stored == EpisodeState.SKIPPED ? Action.NONE : Action.RETRY;
            case REMOVING, RESTARTING -> Action.NONE;
            case DOWNLOADING, QUEUED -> Action.PAUSE;
            case NONE -> Action.NONE;
        };
    }

    /**
     * Single-episode resume and restart are offered for every paused row that is not deleted and
     * has no add/remove/prepare in flight. A whole-group pause is not an exclusion: the row
     * actions release or restart only that exact episode while its siblings remain paused.
     */
    public static boolean allowsPausedActions(boolean paused, boolean groupPaused, boolean removed, boolean busy) {
        return paused && !removed && !busy;
    }

    /**
     * Per-episode transfer speed stays visible for an active download unless a whole-group pause
     * covers it. An individually released episode keeps its speed visible while its siblings keep
     * the whole-group stop reason.
     */
    public static boolean showsTransferSpeed(State record, boolean groupPaused, boolean releasedFromGroupPause) {
        return record == State.DOWNLOADING && (!groupPaused || releasedFromGroupPause);
    }
}
