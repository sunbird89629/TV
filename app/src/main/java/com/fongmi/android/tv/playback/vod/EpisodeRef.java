package com.fongmi.android.tv.playback.vod;

import androidx.annotation.Nullable;

/**
 * Plain identity of one episode the user is looking at, before it becomes a download record.
 *
 * <p>It holds only catalogue identity: subscription scope, site, original VOD id, selected line,
 * the episode's pre-resolution id, the selected quality position and its display label. It never
 * holds the player's resolved URL, headers or a transient list index.</p>
 *
 * <p>The player tags its resolved spec with this value, so the download entry can prove that the
 * spec belongs to exactly this episode. {@code com.fongmi.download.DownloadTarget} turns the same
 * fields into the persisted download id.</p>
 */
public record EpisodeRef(String siteKey, String subscriptionKey, String vodId, String vodName,
                         String lineKey, String lineName, String episodeKey, String episodeName,
                         String qualityName, int qualityPosition) {

    public EpisodeRef {
        siteKey = value(siteKey);
        subscriptionKey = value(subscriptionKey);
        vodId = value(vodId);
        vodName = value(vodName);
        lineKey = value(lineKey);
        lineName = value(lineName);
        episodeKey = value(episodeKey);
        episodeName = value(episodeName);
        qualityName = value(qualityName);
    }

    private static String value(@Nullable String value) {
        return value == null ? "" : value.trim();
    }
}
