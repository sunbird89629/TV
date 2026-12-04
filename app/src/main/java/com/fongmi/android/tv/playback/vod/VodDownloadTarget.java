package com.fongmi.android.tv.playback.vod;

import androidx.annotation.Nullable;

import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.Result;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;

/**
 * Stable identity of one user-approved VOD episode download.
 *
 * <p>The identity is the episode the user currently sees: subscription scope, site, original VOD
 * id, selected line, the episode's pre-resolution id and the selected quality position. It never
 * contains the player's resolved/signed URL, HTTP headers or a transient list index, so revisiting
 * the same episode maps to the same download record while a source/line/quality change maps to a
 * new one.</p>
 *
 * <p>The same value is used as the tag on the {@code PlaySpec} that is actually playing, which
 * lets the download entry prove that a resolved spec belongs to this exact episode before any
 * bytes are requested.</p>
 */
public final class VodDownloadTarget {

    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final String SEPARATOR = "\u001f";
    private static final String VERSION = "v1";

    private final String siteKey;
    private final String subscriptionKey;
    private final String vodId;
    private final String vodName;
    private final String lineKey;
    private final String lineName;
    private final String episodeKey;
    private final String episodeName;
    private final String qualityKey;
    private final String qualityName;

    private VodDownloadTarget(String siteKey, String subscriptionKey, String vodId, String vodName, String lineKey, String lineName, String episodeKey, String episodeName, String qualityKey, String qualityName) {
        this.siteKey = siteKey;
        this.subscriptionKey = subscriptionKey;
        this.vodId = vodId;
        this.vodName = vodName;
        this.lineKey = lineKey;
        this.lineName = lineName;
        this.episodeKey = episodeKey;
        this.episodeName = episodeName;
        this.qualityKey = qualityKey;
        this.qualityName = qualityName;
    }

    @Nullable
    public static VodDownloadTarget create(String siteKey, String subscriptionKey, String vodId, String vodName, Flag flag, Episode episode, @Nullable Result quality, int qualityPosition) {
        siteKey = value(siteKey);
        subscriptionKey = value(subscriptionKey);
        vodId = value(vodId);
        if (siteKey.isEmpty() || vodId.isEmpty() || flag == null || episode == null) return null;
        String episodeKey = value(episode.getUrl());
        if (episodeKey.isEmpty()) return null;
        // Position 0 is the site default, so it adds no identity. A user-picked quality does.
        // The request, not a per-result quality list, decides this, so preload transitions and
        // replays keep the same identity.
        String qualityKey = qualityPosition > 0 ? String.valueOf(qualityPosition) : "";
        String qualityName = qualityName(quality, qualityPosition);
        return new VodDownloadTarget(siteKey, subscriptionKey, vodId, value(vodName), flag.getFlag(), flag.getShow(), episodeKey, episode.getName(), qualityKey, qualityName);
    }

    public String getId() {
        String canonical = String.join(SEPARATOR, VERSION, subscriptionKey, siteKey, vodId, lineKey, episodeKey, qualityKey);
        return "vod-" + hex(sha256(canonical));
    }

    /**
     * Stable identity of the download group this episode belongs to.
     *
     * <p>It uses the same subscription, site, VOD, line and quality inputs as {@link #getId()},
     * but deliberately omits the episode key so adding or removing episodes does not create a new
     * group. Display labels are not hashed because they can change with localization.</p>
     */
    public String getGroupId() {
        String canonical = String.join(SEPARATOR, VERSION, subscriptionKey, siteKey, vodId, lineKey, qualityKey);
        return "vod-group-" + hex(sha256(canonical));
    }

    /** Title stored with the download record. Includes the episode because the record has one title. */
    public String getDisplayTitle() {
        if (vodName.isEmpty()) return episodeName;
        if (episodeName.isEmpty()) return vodName;
        return vodName + " · " + episodeName;
    }

    public String getVodName() {
        return vodName;
    }

    public String getEpisodeName() {
        return episodeName;
    }

    public String getLineName() {
        return lineName;
    }

    public String getQualityName() {
        return qualityName;
    }

    public String getSiteKey() {
        return siteKey;
    }

    public String getSubscriptionKey() {
        return subscriptionKey;
    }

    public String getVodId() {
        return vodId;
    }

    public String getLineKey() {
        return lineKey;
    }

    public String getEpisodeKey() {
        return episodeKey;
    }

    public String getQualityKey() {
        return qualityKey;
    }

    /**
     * Rebuilds a target from its persisted original identity. The parts never contain a resolved
     * URL or headers; retaining them lets a retry resolve the source again with the same download
     * id and the same line/quality.
     */
    @Nullable
    public static VodDownloadTarget restore(@Nullable String siteKey, @Nullable String subscriptionKey,
                                            @Nullable String vodId, @Nullable String vodName,
                                            @Nullable String lineKey, @Nullable String lineName,
                                            @Nullable String episodeKey, @Nullable String episodeName,
                                            @Nullable String qualityKey, @Nullable String qualityName) {
        siteKey = value(siteKey);
        subscriptionKey = value(subscriptionKey);
        vodId = value(vodId);
        episodeKey = value(episodeKey);
        if (siteKey.isEmpty() || vodId.isEmpty() || episodeKey.isEmpty()) return null;
        return new VodDownloadTarget(siteKey, subscriptionKey, vodId, value(vodName),
                value(lineKey), value(lineName), episodeKey, value(episodeName),
                value(qualityKey), value(qualityName));
    }

    private static String qualityName(@Nullable Result quality, int qualityPosition) {
        if (quality == null || quality.getUrl().getValues().isEmpty()) return "";
        if (!quality.getUrl().isMulti()) return "";
        return value(quality.getUrl().n(qualityPosition));
    }

    private static String value(@Nullable String value) {
        return value == null ? "" : value.trim();
    }

    private static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xff;
            out[i * 2] = HEX[value >>> 4];
            out[i * 2 + 1] = HEX[value & 0x0f];
        }
        return new String(out);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    @Override
    public boolean equals(@Nullable Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof VodDownloadTarget it)) return false;
        return Objects.equals(siteKey, it.siteKey) && Objects.equals(subscriptionKey, it.subscriptionKey) && Objects.equals(vodId, it.vodId) && Objects.equals(lineKey, it.lineKey) && Objects.equals(episodeKey, it.episodeKey) && Objects.equals(qualityKey, it.qualityKey);
    }

    @Override
    public int hashCode() {
        return Objects.hash(siteKey, subscriptionKey, vodId, lineKey, episodeKey, qualityKey);
    }
}
