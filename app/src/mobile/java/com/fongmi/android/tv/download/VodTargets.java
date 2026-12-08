package com.fongmi.android.tv.download;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.playback.vod.EpisodeRef;
import com.fongmi.download.DownloadTarget;

/**
 * Turns the player's plain episode identity into the download module's record identity.
 *
 * <p>Both types carry the same inputs; only the persisted hash lives in the module, so this is the
 * single place where a playing episode becomes a download record.</p>
 */
public final class VodTargets {

    private VodTargets() {
    }

    @Nullable
    public static DownloadTarget of(@Nullable EpisodeRef ref) {
        if (ref == null) return null;
        return DownloadTarget.create(ref.siteKey(), ref.subscriptionKey(), ref.vodId(), ref.vodName(),
                ref.lineKey(), ref.lineName(), ref.episodeKey(), ref.episodeName(),
                ref.qualityName(), ref.qualityPosition());
    }
}
