package com.fongmi.download;

import androidx.annotation.Nullable;

/**
 * One discovered follow update. A reminder is created when a check finds a new episode, before
 * any download is prepared or completed, so it is an update-discovery record rather than a
 * download-success record.
 *
 * <p>The record deliberately stores only catalogue identity, display labels and one-way
 * fingerprints/ids. It never stores the subscription URL, a signed episode link, HTTP headers or
 * a token-bearing address.</p>
 */
public record OfflineFollowReminder(String id, String followId, String title, String episodeName,
                                    String siteKey, String vodId, String lineKey, String lineLabel,
                                    String qualityName, int qualityPosition, boolean builtin,
                                    boolean useParse, String subscriptionFingerprint,
                                    long discoveredAt, boolean homePending, boolean systemPending) {

    public OfflineFollowReminder {
        id = clean(id);
        followId = clean(followId);
        title = clean(title);
        episodeName = clean(episodeName);
        siteKey = clean(siteKey);
        vodId = clean(vodId);
        lineKey = clean(lineKey);
        lineLabel = clean(lineLabel);
        qualityName = clean(qualityName);
        qualityPosition = Math.max(0, qualityPosition);
        subscriptionFingerprint = clean(subscriptionFingerprint);
        discoveredAt = Math.max(0, discoveredAt);
    }

    public static OfflineFollowReminder discovered(OfflineFollowStore.Follow follow,
                                                   DownloadTarget target, @Nullable String episodeName,
                                                   long now) {
        return discovered(follow, target, episodeName, now, true);
    }

    /**
     * Creates one discovery record. Foreground checks pass {@code notifySystem == false} so the
     * episode still reaches the independently deduped in-app prompt but never creates a system
     * notification. Only scheduled/background discovery keeps the system flag pending.
     */
    public static OfflineFollowReminder discovered(OfflineFollowStore.Follow follow,
                                                   DownloadTarget target, @Nullable String episodeName,
                                                   long now, boolean notifySystem) {
        if (follow == null || target == null || target.getId().isEmpty()) return null;
        String name = clean(episodeName);
        if (name.isEmpty()) name = target.getEpisodeName();
        String title = clean(follow.title());
        if (title.isEmpty()) title = target.getVodName();
        return new OfflineFollowReminder(target.getId(), follow.id(), title, name,
                target.getSiteKey(), target.getVodId(), target.getLineKey(),
                target.getLineName(), target.getQualityName(),
                qualityPosition(target.getQualityKey()), follow.builtin(), follow.useParse(),
                follow.subscriptionFingerprint(), now, true, notifySystem);
    }

    public boolean hasId() {
        return !id.isEmpty();
    }

    /** True when enough safe catalogue identity exists to ask the host to open the episode online. */
    public boolean routableOnline() {
        return !id.isEmpty() && !followId.isEmpty() && !siteKey.isEmpty() && !vodId.isEmpty()
                && !lineKey.isEmpty() && !subscriptionFingerprint.isEmpty();
    }

    public OfflineFollowReminder withHomeDelivered() {
        if (!homePending) return this;
        return new OfflineFollowReminder(id, followId, title, episodeName, siteKey, vodId,
                lineKey, lineLabel, qualityName, qualityPosition, builtin, useParse,
                subscriptionFingerprint, discoveredAt, false, systemPending);
    }

    public OfflineFollowReminder withSystemDelivered() {
        if (!systemPending) return this;
        return new OfflineFollowReminder(id, followId, title, episodeName, siteKey, vodId,
                lineKey, lineLabel, qualityName, qualityPosition, builtin, useParse,
                subscriptionFingerprint, discoveredAt, homePending, false);
    }

    public Target target() {
        return new Target(id, followId, title, episodeName, siteKey, vodId, lineKey, lineLabel,
                qualityName, qualityPosition, builtin, useParse, subscriptionFingerprint);
    }

    /** Safe routing target handed to the mobile host; never contains an episode link or token. */
    public record Target(String id, String followId, String title, String episodeName,
                         String siteKey, String vodId, String lineKey, String lineLabel,
                         String qualityName, int qualityPosition, boolean builtin,
                         boolean useParse, String subscriptionFingerprint) {

        public Target {
            id = clean(id);
            followId = clean(followId);
            title = clean(title);
            episodeName = clean(episodeName);
            siteKey = clean(siteKey);
            vodId = clean(vodId);
            lineKey = clean(lineKey);
            lineLabel = clean(lineLabel);
            qualityName = clean(qualityName);
            qualityPosition = Math.max(0, qualityPosition);
            subscriptionFingerprint = clean(subscriptionFingerprint);
        }

        public boolean routableOnline() {
            return !id.isEmpty() && !siteKey.isEmpty() && !vodId.isEmpty()
                    && !lineKey.isEmpty() && !subscriptionFingerprint.isEmpty();
        }
    }

    private static int qualityPosition(@Nullable String qualityKey) {
        String key = clean(qualityKey);
        if (key.isEmpty()) return 0;
        try {
            return Math.max(0, Integer.parseInt(key));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String clean(@Nullable String value) {
        return value == null ? "" : value.trim();
    }
}
