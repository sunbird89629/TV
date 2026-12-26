package com.fongmi.download;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Durable grouping index for whole-series offline downloads.
 *
 * <p>This app-private store keeps the group labels, episode order and pause and delete decisions.
 * It retains the approved source identity so resume and retry can look up the episode again.
 * Some sources use a URL as the original episode key. The resolved request and HTTP headers
 * stay with Media3. The store does not mirror Media3 task state: the
 * {@link State} recorded here is the producer's bookkeeping (was the episode submitted, did the
 * producer skip it, did submission fail) and the downloads list keeps media3 as the source of
 * truth for queued/running/completed progress. A group item whose id has no media3 record is
 * therefore shown as not queued instead of trusting stale bookkeeping.</p>
 *
 * <p>Writes are serialized with a process-wide lock and persisted with a synchronous commit, so
 * two callers (the batch producer and the downloads list) can hold their own instance while
 * still observing each other's updates across process restarts. Readers share a decoded snapshot
 * until the payload changes.</p>
 *
 * <p>A skipped or failed episode also records one closed {@link Reason} code explaining why the
 * producer stopped it. Only the code is stored, never a message, URL, header or exception text;
 * the downloads list maps it to a localized label. The reason is optional: rows written by an
 * older build (and rows a future build may write with an unknown code) have no usable reason and
 * keep the generic label.</p>
 *
 * <p>Merge rules for {@link #save(Series)}:</p>
 * <ul>
 *     <li>The series is matched by id; a saved series moves to the front of {@link #list()}.</li>
 *     <li>Incoming episodes are placed first in the submitted order, older episodes keep their
 *     relative order after them and are never dropped.</li>
 *     <li>An incoming {@link State#PENDING} retry keeps a previously recorded terminal
 *     {@link State#FAILED}/{@link State#SKIPPED} state until an explicit
 *     {@link #update(String, String, State)} reports the new state.</li>
 *     <li>Non-blank incoming labels (series title, line, quality, episode title) refresh the
 *     stored labels; blank values keep the previous label.</li>
 * </ul>
 */
public final class OfflineSeriesStore {

    public enum State {
        PENDING, QUEUED, FAILED, SKIPPED
    }

    /**
     * Closed set of diagnostic codes explaining a {@link State#SKIPPED} or {@link State#FAILED}
     * episode. The constants are persisted by name, so they must stay stable; an unknown persisted
     * name decodes to no reason instead of failing the library. The names deliberately carry no
     * user text: localization lives in the mobile string resources.
     */
    public enum Reason {
        /** The batch could not confirm the original subscription and site definition. */
        SOURCE_CHANGED,
        /** The episode has no source ID or the source returned no media address. */
        NO_SOURCE,
        /** The source cannot be fetched outside the player (local site, resolved id, non-media URL). */
        UNSUPPORTED_SOURCE,
        /**
         * The source response needs the playback parser, so it is not a direct download. This is
         * the generic code written by older builds; new rows use one of the three specific codes
         * below, which keep the same meaning and are localized separately.
         */
        REQUIRES_PARSE,
        /** The playback result marks the episode for parsing ({@code Result.needParse()}). */
        REQUIRES_PARSE_SOURCE_FLAG,
        /** The active configuration selects parsing ({@code Result.isUseParse()}). */
        REQUIRES_PARSE_CONFIG,
        /** The playback result has an address prefix ({@code Result.getPlayUrl()}). */
        REQUIRES_PARSE_PLAY_URL,
        /** The source supplied a playback authentication context. */
        PLAYBACK_AUTH,
        /** The source returned an expanded episode list instead of one direct episode. */
        EXPANDED_EPISODE,
        /** The source answered for a different line than the approved one. */
        LINE_CHANGED,
        /** The approved quality position no longer exists or now carries a different label. */
        QUALITY_MISMATCH,
        /** {@link com.fongmi.download.DownloadRejection#UNAVAILABLE}. */
        PLAN_UNAVAILABLE,
        /** {@link com.fongmi.download.DownloadRejection#NOT_RESOLVED}. */
        PLAN_NOT_RESOLVED,
        /** {@link com.fongmi.download.DownloadRejection#LIVE}. */
        PLAN_LIVE,
        /** {@link com.fongmi.download.DownloadRejection#DRM}. */
        PLAN_DRM,
        /** {@link com.fongmi.download.DownloadRejection#UNSUPPORTED_SOURCE}. */
        PLAN_UNSUPPORTED_SOURCE,
        /** {@link com.fongmi.download.DownloadRejection#UNSUPPORTED_MULTIPLE}. */
        PLAN_UNSUPPORTED_MULTIPLE,
        /** {@link com.fongmi.download.DownloadRejection#UNSUPPORTED_FORMAT}. */
        PLAN_UNSUPPORTED_FORMAT,
        /** The resolved plan no longer belongs to the approved episode identity. */
        TARGET_CHANGED,
        /** Resolving the original source failed or timed out; a retry may succeed. */
        RESOLUTION_FAILED,
        /** The media3 prepare/add step failed; a retry may succeed. */
        PREPARATION_FAILED,
        TRANSFER_FAILED,
        MEDIA_ACCESS_DENIED,
        MEDIA_NOT_FOUND,
        MEDIA_SERVER_ERROR;

        /**
         * The single mapping from an HTTP status to a reason, shared by the transfer callback and
         * the preparation callback, so both stages report the same cause for the same code.
         */
        static Reason fromHttpCode(int code) {
            return switch (code) {
                case 401, 403 -> MEDIA_ACCESS_DENIED;
                case 404, 410 -> MEDIA_NOT_FOUND;
                default -> MEDIA_SERVER_ERROR;
            };
        }

        boolean isRetryableResolutionIssue() {
            return this == SOURCE_CHANGED || this == NO_SOURCE
                    || this == LINE_CHANGED || this == QUALITY_MISMATCH;
        }
    }

    public record Episode(String id, String title, State state, @Nullable Reason reason) {

        public Episode {
            id = normalize(id);
            title = normalize(title);
            state = state == null ? State.PENDING : state;
            reason = state == State.SKIPPED || state == State.FAILED ? reason : null;
        }

        public Episode(String id, String title, State state) {
            this(id, title, state, null);
        }
    }

    /**
     * Durable, original-source context for one download group.
     *
     * <p>This is the information the user approved: a subscription fingerprint, site key, line and
     * quality position. It deliberately contains no subscription URL (which may carry a token), no
     * resolved media URL, HTTP header or player position, so retrying can resolve the source again
     * instead of replaying an expired address.
     * A row written before this context existed simply has none, and callers must fall back to the
     * record's own request or ask the user to download again from the playback page.</p>
     */
    static record Source(String subscriptionFingerprint, String siteKey, String lineKey, String lineLabel,
                         String qualityLabel, int qualityPosition, boolean builtin, boolean useParse) {

        Source {
            subscriptionFingerprint = normalize(subscriptionFingerprint);
            siteKey = normalize(siteKey);
            lineKey = normalize(lineKey);
            lineLabel = normalize(lineLabel);
            qualityLabel = normalize(qualityLabel);
            qualityPosition = Math.max(0, qualityPosition);
        }
    }

    /** Original identity of one approved episode; never a resolved URL or request header. */
    static record SourceEpisode(String sourceId, String vodId, String vodName, String lineName,
                                String episodeKey, String episodeName, String qualityKey,
                                String qualityName) {

        SourceEpisode {
            sourceId = normalize(sourceId);
            vodId = normalize(vodId);
            vodName = normalize(vodName);
            lineName = normalize(lineName);
            episodeKey = normalize(episodeKey);
            episodeName = normalize(episodeName);
            qualityKey = normalize(qualityKey);
            qualityName = normalize(qualityName);
        }
    }

    /** Immutable snapshot of a group's original source context and its per-episode identities. */
    static record GroupSource(@Nullable Source source, Map<String, SourceEpisode> episodes) {

        GroupSource {
            episodes = episodes == null
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(episodes));
        }
    }

    public record Series(String id, String title, String line, String quality, List<Episode> episodes,
                         long submittedAt, boolean paused) {

        public Series(String id, String title, String line, String quality, List<Episode> episodes) {
            this(id, title, line, quality, episodes, 0, false);
        }

        public Series {
            id = normalize(id);
            title = normalize(title);
            line = normalize(line);
            quality = normalize(quality);
            List<Episode> copy = new ArrayList<>();
            if (episodes != null) {
                for (Episode episode : episodes) {
                    if (episode != null) copy.add(episode);
                }
            }
            episodes = Collections.unmodifiableList(copy);
        }
    }

    /** Main-thread notification that a grouped series was saved or updated. */
    public interface Listener {
        void onSeriesChanged();
    }

    private static final String PREFS = "offline_series_library";
    private static final String KEY = "library";
    private static final int VERSION = 1;
    private static final Object LOCK = new Object();
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    @Nullable
    private static volatile Handler mainHandler;
    private static String cachedPayload;
    private static Library cachedLibrary;

    private final SharedPreferences preferences;

    public OfflineSeriesStore(Context context) {
        Context required = Objects.requireNonNull(context, "context");
        Context application = required.getApplicationContext();
        this.preferences = (application == null ? required : application)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * Merges the submitted series and its episodes into the library.
     *
     * <p>Invalid input (null series, blank series id) is ignored. Episodes with a blank id are
     * dropped; duplicate incoming ids keep the first submitted position and labels.</p>
     */
    public void save(Series series) {
        save(series, null, null);
    }

    /**
     * Merges the submitted series and stores (or refreshes) the original source context in the
     * same synchronous commit. Passing {@code null} leaves any existing context untouched.
     */
    void save(Series series, @Nullable Source source, @Nullable Map<String, SourceEpisode> episodes) {
        if (series == null || series.id().isEmpty()) return;
        boolean changed;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            merge(library, series);
            StoredSeries target = library.find(series.id());
            if (target != null) {
                if (source != null) target.source = source;
                if (episodes != null) {
                    // Explicit submissions replace the source snapshot for these episodes.
                    for (Episode episode : series.episodes()) {
                        if (!episodes.containsKey(episode.id())) {
                            target.sourceEpisodes.remove(episode.id());
                        }
                    }
                    for (Map.Entry<String, SourceEpisode> entry : episodes.entrySet()) {
                        String id = normalize(entry.getKey());
                        SourceEpisode value = entry.getValue();
                        if (!id.isEmpty() && value != null && !value.sourceId().isEmpty()) {
                            target.sourceEpisodes.put(id, value);
                        }
                    }
                }
            }
            changed = persist(before, encode(library));
        }
        if (changed) notifyListeners();
    }

    /** True when the group was submitted at least once, even if its source context is missing. */
    boolean hasSeries(@Nullable String seriesId) {
        String id = normalize(seriesId);
        if (id.isEmpty()) return false;
        synchronized (LOCK) {
            return readLibrary().find(id) != null;
        }
    }

    /** Original source context, or {@code null} for a group written before context was stored. */
    @Nullable
    GroupSource source(@Nullable String seriesId) {
        String id = normalize(seriesId);
        if (id.isEmpty()) return null;
        synchronized (LOCK) {
            StoredSeries target = readLibrary().find(id);
            if (target == null || (target.source == null && target.sourceEpisodes.isEmpty())) return null;
            return new GroupSource(target.source, target.sourceEpisodes);
        }
    }

    @Nullable
    OfflineArtwork.Key artworkKey(String groupId) {
        synchronized (LOCK) {
            return artworkKey(readLibrary().find(groupId));
        }
    }

    boolean hasArtwork(OfflineArtwork.Key key) {
        synchronized (LOCK) {
            for (StoredSeries series : readLibrary().series) {
                if (key.equals(artworkKey(series))) return true;
            }
            return false;
        }
    }

    Set<String> activeArtworkIds() {
        synchronized (LOCK) {
            Set<String> ids = new HashSet<>();
            for (StoredSeries series : readLibrary().series) {
                OfflineArtwork.Key key = artworkKey(series);
                if (key != null) ids.add(key.fileId());
            }
            return ids;
        }
    }

    @Nullable
    private static OfflineArtwork.Key artworkKey(@Nullable StoredSeries series) {
        if (series == null || series.source == null || series.source.siteKey().isEmpty()
                || series.source.subscriptionFingerprint().isEmpty()
                || series.episodes.stream().noneMatch(episode -> !episode.removed)) return null;
        for (SourceEpisode episode : series.sourceEpisodes.values()) {
            if (!episode.vodId().isEmpty()) {
                return new OfflineArtwork.Key(series.source.subscriptionFingerprint(),
                        series.source.siteKey(), episode.vodId());
            }
        }
        return null;
    }

    /** Durable whole-group pause flag. It is independent of the download list's record state. */
    boolean isPaused(@Nullable String seriesId) {
        String id = normalize(seriesId);
        if (id.isEmpty()) return false;
        synchronized (LOCK) {
            StoredSeries target = readLibrary().find(id);
            return target != null && target.paused;
        }
    }

    /**
     * True when any group containing this exact episode id is whole-group paused. Membership is
     * matched by the stored episode id, never by title or by the caller's current list.
     */
    boolean isPausedEpisode(@Nullable String episodeId) {
        String id = normalize(episodeId);
        if (id.isEmpty()) return false;
        synchronized (LOCK) {
            for (StoredSeries series : readLibrary().series) {
                if (!series.paused) continue;
                for (StoredEpisode episode : series.episodes) {
                    if (episode.id.equals(id)) return true;
                }
            }
            return false;
        }
    }

    /**
     * Finds the group that owns this exact download record id. The download identity already
     * encodes the group fields, so matching the stored episode id is the only lookup needed.
     */
    @Nullable
    String groupIdForEpisode(@Nullable String episodeId) {
        String id = normalize(episodeId);
        if (id.isEmpty()) return null;
        synchronized (LOCK) {
            for (StoredSeries series : readLibrary().series) {
                for (StoredEpisode episode : series.episodes) {
                    if (episode.id.equals(id)) return series.id;
                }
            }
            return null;
        }
    }

    /**
     * Writes the durable pause flag. Unknown groups are ignored: a legacy single record has no
     * group row, and its pause state stays in media3 alone.
     */
    boolean setPaused(@Nullable String seriesId, boolean paused) {
        String id = normalize(seriesId);
        if (id.isEmpty()) return false;
        boolean changed;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            StoredSeries target = library.find(id);
            if (target == null || target.paused == paused) return false;
            target.paused = paused;
            changed = persist(before, encode(library));
        }
        if (changed) notifyListeners();
        return changed;
    }

    /**
     * Remembers that the user deleted one media3 record, so a later resume cannot mistake the
     * remaining bookkeeping for an approved episode that was never enqueued. A new explicit
     * submission of the same episode clears the tombstone.
     */
    boolean markRemoved(@Nullable String episodeId) {
        String id = normalize(episodeId);
        if (id.isEmpty()) return false;
        return markRemovedAll(Collections.singletonList(id));
    }

    /** Persists every matching tombstone with one read/decode/persist instead of one per id. */
    boolean markRemovedAll(@Nullable Collection<String> episodeIds) {
        if (episodeIds == null || episodeIds.isEmpty()) return false;
        Set<String> ids = new LinkedHashSet<>();
        for (String episodeId : episodeIds) {
            String id = normalize(episodeId);
            if (!id.isEmpty()) ids.add(id);
        }
        if (ids.isEmpty()) return false;
        boolean changed = false;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            for (StoredSeries series : library.series) {
                for (StoredEpisode episode : series.episodes) {
                    if (ids.contains(episode.id) && !episode.removed) {
                        episode.removed = true;
                        changed = true;
                    }
                }
            }
            if (changed) changed = persist(before, encode(library));
        }
        if (changed) notifyListeners();
        return changed;
    }

    /** True when the user deleted the record and has not explicitly submitted it again. */
    boolean isRemoved(@Nullable String seriesId, @Nullable String episodeId) {
        String series = normalize(seriesId);
        String episode = normalize(episodeId);
        if (series.isEmpty() || episode.isEmpty()) return false;
        synchronized (LOCK) {
            StoredSeries target = readLibrary().find(series);
            if (target == null) return false;
            for (StoredEpisode stored : target.episodes) {
                if (stored.id.equals(episode)) return stored.removed;
            }
            return false;
        }
    }

    /** Tombstone lookup without knowing which group owns the recorded id. */
    boolean isRemoved(@Nullable String episodeId) {
        String id = normalize(episodeId);
        if (id.isEmpty()) return false;
        synchronized (LOCK) {
            for (StoredSeries series : readLibrary().series) {
                for (StoredEpisode episode : series.episodes) {
                    if (episode.id.equals(id) && episode.removed) return true;
                }
            }
            return false;
        }
    }

    /**
     * Stable one-way fingerprint of the active subscription URL. Keeping only this prevents a
     * token-bearing URL from being copied into the grouping store while still proving that the
     * current subscription is the one the user approved.
     */
    static String fingerprint(@Nullable String value) {
        String text = normalize(value);
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            char[] hex = new char[bytes.length * 2];
            char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < bytes.length; i++) {
                int current = bytes[i] & 0xff;
                hex[i * 2] = digits[current >>> 4];
                hex[i * 2 + 1] = digits[current & 0x0f];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    /** Records the producer's bookkeeping for one known episode. Unknown ids are ignored. */
    public void update(String seriesId, String episodeId, State state) {
        update(seriesId, episodeId, state, null);
    }

    /**
     * Records the producer's state. Only failed and skipped episodes keep a reason code.
     * Unknown episode IDs are ignored.
     */
    public void update(String seriesId, String episodeId, State state, @Nullable Reason reason) {
        if (seriesId == null || episodeId == null || state == null) return;
        String id = normalize(seriesId);
        String episode = normalize(episodeId);
        if (id.isEmpty() || episode.isEmpty()) return;
        boolean changed;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            changed = update(library, id, episode, state, reason);
            if (changed) changed = persist(before, encode(library));
        }
        if (changed) notifyListeners();
    }

    /** Records the final transfer error for an exact episode in the library. */
    void recordTransferFailure(String id, Reason reason) {
        boolean changed = false;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            for (StoredSeries series : library.series) {
                for (StoredEpisode episode : series.episodes) {
                    if (!episode.id.equals(id) || episode.removed || episode.state == State.SKIPPED) continue;
                    if (episode.state == State.FAILED && episode.reason == reason) continue;
                    episode.state = State.FAILED;
                    episode.reason = reason;
                    changed = true;
                }
            }
            if (changed) changed = persist(before, encode(library));
        }
        if (changed) notifyListeners();
    }

    /** Immutable ordered snapshot, newest submitted series first. */
    public List<Series> list() {
        synchronized (LOCK) {
            Library library = readLibrary();
            List<Series> result = new ArrayList<>(library.series.size());
            for (StoredSeries stored : library.series) {
                List<Episode> episodes = new ArrayList<>(stored.episodes.size());
                for (StoredEpisode episode : stored.episodes) {
                    episodes.add(new Episode(episode.id, episode.title, episode.state, episode.reason));
                }
                result.add(new Series(stored.id, stored.title, stored.line, stored.quality, episodes,
                        stored.submittedAt, stored.paused));
            }
            return Collections.unmodifiableList(result);
        }
    }

    public void addListener(Listener listener) {
        if (listener != null && !LISTENERS.contains(listener)) LISTENERS.add(listener);
    }

    public void removeListener(Listener listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    private void notifyListeners() {
        if (LISTENERS.isEmpty()) return;
        if (Looper.myLooper() == Looper.getMainLooper()) dispatchListeners();
        else mainHandler().post(OfflineSeriesStore::dispatchListeners);
    }

    private static Handler mainHandler() {
        Handler handler = mainHandler;
        if (handler != null) return handler;
        synchronized (LOCK) {
            handler = mainHandler;
            if (handler == null) {
                handler = new Handler(Looper.getMainLooper());
                mainHandler = handler;
            }
            return handler;
        }
    }

    private static void dispatchListeners() {
        for (Listener listener : LISTENERS) {
            try {
                listener.onSeriesChanged();
            } catch (RuntimeException ignored) {
                // A UI listener must not be able to break the caller that saved the series.
            }
        }
    }

    private static void merge(Library library, Series incoming) {
        StoredSeries target = library.find(incoming.id());
        if (target == null) {
            target = new StoredSeries(incoming.id());
            library.series.add(0, target);
        } else {
            library.series.remove(target);
            library.series.add(0, target);
        }
        target.title = refresh(target.title, incoming.title());
        target.line = refresh(target.line, incoming.line());
        target.quality = refresh(target.quality, incoming.quality());
        target.order = ++library.sequence;
        target.submittedAt = System.currentTimeMillis();

        Map<String, StoredEpisode> previous = new LinkedHashMap<>();
        for (StoredEpisode episode : target.episodes) previous.putIfAbsent(episode.id, episode);

        List<StoredEpisode> merged = new ArrayList<>(target.episodes.size() + incoming.episodes().size());
        Set<String> seen = new LinkedHashSet<>();
        for (Episode episode : incoming.episodes()) {
            if (episode.id().isEmpty() || !seen.add(episode.id())) continue;
            StoredEpisode old = previous.get(episode.id());
            String title = refresh(old == null ? "" : old.title, episode.title());
            State state = episode.state();
            Reason reason = episode.reason();
            if (state == State.PENDING && old != null && isTerminal(old.state)) {
                // A retry resubmission is not proof that the earlier failure was resolved. Keep
                // the terminal bookkeeping (and its skip reason) until the producer reports the
                // specific new state.
                state = old.state;
                reason = old.reason;
            }
            StoredEpisode next = new StoredEpisode(episode.id(), title, state, reason);
            // An explicit submission is the user asking for this episode again.
            next.removed = false;
            merged.add(next);
        }
        for (StoredEpisode old : target.episodes) {
            if (!seen.contains(old.id)) merged.add(old);
        }
        target.episodes = merged;
    }

    private static boolean update(Library library, String seriesId, String episodeId, State state, @Nullable Reason reason) {
        StoredSeries target = library.find(seriesId);
        if (target == null) return false;
        Reason next = state == State.SKIPPED || state == State.FAILED ? reason : null;
        for (StoredEpisode episode : target.episodes) {
            if (!episode.id.equals(episodeId)) continue;
            if (episode.state == state && episode.reason == next) return false;
            episode.state = state;
            episode.reason = next;
            return true;
        }
        return false;
    }

    /**
     * Writes only when the encoded payload changed. Comparing the payload keeps repeated
     * submissions from committing identical data, and keeps update notifications accurate.
     */
    private boolean persist(@Nullable String before, String after) {
        if (after.equals(before)) return false;
        try {
            return preferences.edit().putString(KEY, after).commit();
        } catch (RuntimeException ignored) {
            // The next save retries. The caller's input is not lost from the producer's view.
            return false;
        }
    }

    @Nullable
    private String read() {
        try {
            return preferences.getString(KEY, null);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** Call under LOCK. Mutations decode their own copy. */
    private Library readLibrary() {
        String payload = read();
        if (cachedLibrary == null || !Objects.equals(cachedPayload, payload)) {
            cachedLibrary = decode(payload);
            cachedPayload = payload;
        }
        return cachedLibrary;
    }

    private static Library decode(@Nullable String raw) {
        Library library = new Library();
        if (raw == null || raw.isEmpty()) return library;
        try {
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) return library;
            JsonObject root = parsed.getAsJsonObject();
            library.sequence = number(root, "sequence", 0L);
            JsonElement stored = root.get("series");
            if (stored == null || !stored.isJsonArray()) return library;
            Set<String> ids = new LinkedHashSet<>();
            for (JsonElement element : stored.getAsJsonArray()) {
                if (!element.isJsonObject()) continue;
                StoredSeries series = decodeSeries(element.getAsJsonObject());
                if (series == null || !ids.add(series.id)) continue;
                library.series.add(series);
                library.sequence = Math.max(library.sequence, series.order);
            }
            library.series.sort((first, second) -> Long.compare(second.order, first.order));
            return library;
        } catch (RuntimeException ignored) {
            // Corrupt or partially written data must not break the downloads list. Reset to an
            // empty library; the batch producer can repopulate it by saving again.
            return new Library();
        }
    }

    @Nullable
    private static StoredSeries decodeSeries(JsonObject object) {
        String id = normalize(string(object, "id"));
        if (id.isEmpty()) return null;
        StoredSeries series = new StoredSeries(id);
        series.title = normalize(string(object, "title"));
        series.line = normalize(string(object, "line"));
        series.quality = normalize(string(object, "quality"));
        series.paused = bool(object, "paused", false);
        series.order = number(object, "order", 0L);
        series.submittedAt = number(object, "submittedAt", 0L);
        JsonElement source = object.get("source");
        if (source != null && source.isJsonObject()) {
            series.source = decodeSource(source.getAsJsonObject());
        }
        JsonElement sources = object.get("sourceEpisodes");
        if (sources != null && sources.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : sources.getAsJsonObject().entrySet()) {
                String episodeId = normalize(entry.getKey());
                if (episodeId.isEmpty() || entry.getValue() == null || !entry.getValue().isJsonObject()) continue;
                SourceEpisode sourceEpisode = decodeSourceEpisode(entry.getValue().getAsJsonObject());
                if (sourceEpisode.sourceId().isEmpty()) continue;
                series.sourceEpisodes.put(episodeId, sourceEpisode);
            }
        }
        JsonElement episodes = object.get("episodes");
        if (episodes != null && episodes.isJsonArray()) {
            Set<String> ids = new LinkedHashSet<>();
            for (JsonElement element : episodes.getAsJsonArray()) {
                if (!element.isJsonObject()) continue;
                JsonObject episode = element.getAsJsonObject();
                String episodeId = normalize(string(episode, "id"));
                if (episodeId.isEmpty() || !ids.add(episodeId)) continue;
                Reason reason = reason(string(episode, "reason"));
                State state = state(string(episode, "state"));
                if (state == State.SKIPPED && reason != null && reason.isRetryableResolutionIssue()) {
                    state = State.FAILED;
                }
                StoredEpisode stored = new StoredEpisode(episodeId, normalize(string(episode, "title")), state, reason);
                stored.removed = bool(episode, "removed", false);
                series.episodes.add(stored);
            }
        }
        return series;
    }

    private static String encode(Library library) {
        JsonObject root = new JsonObject();
        root.addProperty("v", VERSION);
        root.addProperty("sequence", library.sequence);
        JsonArray array = new JsonArray();
        for (StoredSeries series : library.series) {
            JsonObject object = new JsonObject();
            object.addProperty("id", series.id);
            object.addProperty("title", series.title);
            object.addProperty("line", series.line);
            object.addProperty("quality", series.quality);
            object.addProperty("order", series.order);
            if (series.submittedAt > 0) object.addProperty("submittedAt", series.submittedAt);
            if (series.paused) object.addProperty("paused", true);
            if (series.source != null) object.add("source", encodeSource(series.source));
            if (!series.sourceEpisodes.isEmpty()) {
                JsonObject sources = new JsonObject();
                for (Map.Entry<String, SourceEpisode> entry : series.sourceEpisodes.entrySet()) {
                    if (entry.getKey() == null || entry.getKey().isEmpty() || entry.getValue() == null) continue;
                    sources.add(entry.getKey(), encodeSourceEpisode(entry.getValue()));
                }
                object.add("sourceEpisodes", sources);
            }
            JsonArray episodes = new JsonArray();
            for (StoredEpisode episode : series.episodes) {
                JsonObject item = new JsonObject();
                item.addProperty("id", episode.id);
                item.addProperty("title", episode.title);
                item.addProperty("state", episode.state.name());
                // Additive and optional: older payloads have no reason, and a reader that does
                // not know the code must fall back to the generic skip label rather than fail.
                if (episode.reason != null) item.addProperty("reason", episode.reason.name());
                if (episode.removed) item.addProperty("removed", true);
                episodes.add(item);
            }
            object.add("episodes", episodes);
            array.add(object);
        }
        root.add("series", array);
        return root.toString();
    }

    private static Source decodeSource(JsonObject object) {
        String fingerprint = string(object, "subscriptionFingerprint");
        if (fingerprint.isEmpty() && object.has("subscriptionUrl")) {
            // Migrate the short-lived prototype field without writing the URL back out.
            fingerprint = fingerprint(string(object, "subscriptionUrl"));
        }
        return new Source(
                fingerprint,
                string(object, "siteKey"),
                string(object, "lineKey"),
                string(object, "lineLabel"),
                string(object, "qualityLabel"),
                (int) number(object, "qualityPosition", 0L),
                bool(object, "builtin", false),
                bool(object, "useParse", false)
        );
    }

    private static JsonObject encodeSource(Source source) {
        JsonObject object = new JsonObject();
        object.addProperty("subscriptionFingerprint", source.subscriptionFingerprint());
        object.addProperty("siteKey", source.siteKey());
        object.addProperty("lineKey", source.lineKey());
        object.addProperty("lineLabel", source.lineLabel());
        object.addProperty("qualityLabel", source.qualityLabel());
        object.addProperty("qualityPosition", source.qualityPosition());
        object.addProperty("builtin", source.builtin());
        object.addProperty("useParse", source.useParse());
        return object;
    }

    private static SourceEpisode decodeSourceEpisode(JsonObject object) {
        return new SourceEpisode(
                string(object, "sourceId"),
                string(object, "vodId"),
                string(object, "vodName"),
                string(object, "lineName"),
                string(object, "episodeKey"),
                string(object, "episodeName"),
                string(object, "qualityKey"),
                string(object, "qualityName")
        );
    }

    private static JsonObject encodeSourceEpisode(SourceEpisode episode) {
        JsonObject object = new JsonObject();
        object.addProperty("sourceId", episode.sourceId());
        object.addProperty("vodId", episode.vodId());
        object.addProperty("vodName", episode.vodName());
        object.addProperty("lineName", episode.lineName());
        object.addProperty("episodeKey", episode.episodeKey());
        object.addProperty("episodeName", episode.episodeName());
        object.addProperty("qualityKey", episode.qualityKey());
        object.addProperty("qualityName", episode.qualityName());
        return object;
    }

    private static State state(@Nullable String value) {
        if (value == null) return State.PENDING;
        try {
            return State.valueOf(value);
        } catch (IllegalArgumentException ignored) {
            return State.PENDING;
        }
    }

    @Nullable
    private static Reason reason(@Nullable String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            return Reason.valueOf(value);
        } catch (IllegalArgumentException ignored) {
            // An older or newer build may have written a code this build does not know.
            return null;
        }
    }

    private static boolean isTerminal(State state) {
        return state == State.FAILED || state == State.SKIPPED;
    }

    private static String refresh(String previous, @Nullable String incoming) {
        String value = normalize(incoming);
        return value.isEmpty() ? previous : value;
    }

    private static String string(JsonObject object, String name) {
        JsonElement element = object.get(name);
        if (element == null || !element.isJsonPrimitive()) return "";
        try {
            return element.getAsString();
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private static long number(JsonObject object, String name, long fallback) {
        JsonElement element = object.get(name);
        if (element == null || !element.isJsonPrimitive()) return fallback;
        try {
            return element.getAsLong();
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static boolean bool(JsonObject object, String name, boolean fallback) {
        JsonElement element = object.get(name);
        if (element == null || !element.isJsonPrimitive()) return fallback;
        try {
            return element.getAsBoolean();
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static String normalize(@Nullable String value) {
        return value == null ? "" : value.trim();
    }

    private static final class Library {
        final List<StoredSeries> series = new ArrayList<>();
        long sequence;

        StoredSeries find(String id) {
            for (StoredSeries stored : series) {
                if (stored.id.equals(id)) return stored;
            }
            return null;
        }
    }

    private static final class StoredSeries {
        final String id;
        List<StoredEpisode> episodes = new ArrayList<>();
        String title = "";
        String line = "";
        String quality = "";
        @Nullable
        Source source;
        final Map<String, SourceEpisode> sourceEpisodes = new LinkedHashMap<>();
        boolean paused;
        long order;
        long submittedAt;

        StoredSeries(String id) {
            this.id = id;
        }
    }

    private static final class StoredEpisode {
        final String id;
        final String title;
        State state;
        @Nullable
        Reason reason;
        boolean removed;

        StoredEpisode(String id, String title, State state, @Nullable Reason reason) {
            this.id = id;
            this.title = title;
            this.state = state;
            this.reason = state == State.SKIPPED || state == State.FAILED ? reason : null;
        }
    }
}
