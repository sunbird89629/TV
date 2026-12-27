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

    /** One row's primary action. Paused rows additionally expose resume and restart. */
    public enum Action {
        NONE, PLAY, PAUSE, RESUME, RETRY, RESTORE
    }

    /** The existing primary action for every non-paused and paused row. */
    public static Action primary(State record, EpisodeState episode, boolean groupPaused, boolean preparing) {
        State media = record == null ? State.NONE : record;
        EpisodeState stored = episode == null ? EpisodeState.NONE : episode;
        if (groupPaused) return Action.NONE;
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
     * Single-episode resume and restart are offered only for an individually paused episode that
     * is not covered by a whole-group pause, not deleted and has no add/remove/prepare in flight.
     */
    public static boolean allowsPausedActions(boolean paused, boolean groupPaused, boolean removed, boolean busy) {
        return paused && !groupPaused && !removed && !busy;
    }
}
