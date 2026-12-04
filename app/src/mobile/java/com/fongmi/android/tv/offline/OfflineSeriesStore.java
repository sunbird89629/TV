package com.fongmi.android.tv.offline;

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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Durable grouping index for whole-series offline downloads.
 *
 * <p>This store keeps only the user-visible grouping: a series id and labels, plus the ordered
 * episode ids and titles that belong to it. It deliberately never stores a media URL, HTTP
 * header, credential or player position. It also does not mirror media3 task state: the
 * {@link State} recorded here is the producer's bookkeeping (was the episode submitted, did the
 * producer skip it, did submission fail) and the downloads list keeps media3 as the source of
 * truth for queued/running/completed progress. A group item whose id has no media3 record is
 * therefore shown as not queued instead of trusting stale bookkeeping.</p>
 *
 * <p>Writes are serialized with a process-wide lock and persisted with a synchronous commit, so
 * two callers (the batch producer and the downloads list) can hold their own instance while
 * still observing each other's updates across process restarts. Payloads are small; the JSON is
 * decoded on read rather than cached so instances cannot drift.</p>
 *
 * <p>A skipped episode also records one {@link Reason} code explaining why the producer skipped
 * it. Only the closed code is stored, never a message, URL, header or exception text; the
 * downloads list maps it to a localized label. The reason is optional: rows written by an older
 * build (and rows a future build may write with an unknown code) have no usable reason and keep
 * the generic skip label.</p>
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
     * Closed set of diagnostic codes explaining a {@link State#SKIPPED} episode. The constants are
     * persisted by name, so they must stay stable; an unknown persisted name decodes to no reason
     * instead of failing the library. The names deliberately carry no user text: localization
     * lives in the mobile string resources.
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
        /** {@link com.fongmi.android.tv.playback.vod.VodDownloadPlan.Rejection#UNAVAILABLE}. */
        PLAN_UNAVAILABLE,
        /** {@link com.fongmi.android.tv.playback.vod.VodDownloadPlan.Rejection#NOT_RESOLVED}. */
        PLAN_NOT_RESOLVED,
        /** {@link com.fongmi.android.tv.playback.vod.VodDownloadPlan.Rejection#LIVE}. */
        PLAN_LIVE,
        /** {@link com.fongmi.android.tv.playback.vod.VodDownloadPlan.Rejection#DRM}. */
        PLAN_DRM,
        /** {@link com.fongmi.android.tv.playback.vod.VodDownloadPlan.Rejection#UNSUPPORTED_SOURCE}. */
        PLAN_UNSUPPORTED_SOURCE,
        /** {@link com.fongmi.android.tv.playback.vod.VodDownloadPlan.Rejection#UNSUPPORTED_MULTIPLE}. */
        PLAN_UNSUPPORTED_MULTIPLE,
        /** {@link com.fongmi.android.tv.playback.vod.VodDownloadPlan.Rejection#UNSUPPORTED_FORMAT}. */
        PLAN_UNSUPPORTED_FORMAT,
        /** The resolved plan no longer belongs to the approved episode identity. */
        TARGET_CHANGED
    }

    public record Episode(String id, String title, State state, @Nullable Reason reason) {

        public Episode {
            id = normalize(id);
            title = normalize(title);
            state = state == null ? State.PENDING : state;
            reason = state == State.SKIPPED ? reason : null;
        }

        public Episode(String id, String title, State state) {
            this(id, title, state, null);
        }
    }

    public record Series(String id, String title, String line, String quality, List<Episode> episodes) {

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
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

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
        if (series == null || series.id().isEmpty()) return;
        boolean changed;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            merge(library, series);
            changed = persist(before, encode(library));
        }
        if (changed) notifyListeners();
    }

    /** Records the producer's bookkeeping for one known episode. Unknown ids are ignored. */
    public void update(String seriesId, String episodeId, State state) {
        update(seriesId, episodeId, state, null);
    }

    /**
     * Records the producer's bookkeeping and, for {@link State#SKIPPED} only, the closed reason
     * code. Any other state stores no reason, so a retried or failed episode can never keep a
     * stale skip explanation. Unknown ids are ignored.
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

    /** Immutable ordered snapshot, newest submitted series first. */
    public List<Series> list() {
        synchronized (LOCK) {
            Library library = decode(read());
            List<Series> result = new ArrayList<>(library.series.size());
            for (StoredSeries stored : library.series) {
                List<Episode> episodes = new ArrayList<>(stored.episodes.size());
                for (StoredEpisode episode : stored.episodes) {
                    episodes.add(new Episode(episode.id, episode.title, episode.state, episode.reason));
                }
                result.add(new Series(stored.id, stored.title, stored.line, stored.quality, episodes));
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
        else MAIN.post(OfflineSeriesStore::dispatchListeners);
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
            merged.add(new StoredEpisode(episode.id(), title, state, reason));
        }
        for (StoredEpisode old : target.episodes) {
            if (!seen.contains(old.id)) merged.add(old);
        }
        target.episodes = merged;
    }

    private static boolean update(Library library, String seriesId, String episodeId, State state, @Nullable Reason reason) {
        StoredSeries target = library.find(seriesId);
        if (target == null) return false;
        Reason next = state == State.SKIPPED ? reason : null;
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
        series.order = number(object, "order", 0L);
        JsonElement episodes = object.get("episodes");
        if (episodes != null && episodes.isJsonArray()) {
            Set<String> ids = new LinkedHashSet<>();
            for (JsonElement element : episodes.getAsJsonArray()) {
                if (!element.isJsonObject()) continue;
                JsonObject episode = element.getAsJsonObject();
                String episodeId = normalize(string(episode, "id"));
                if (episodeId.isEmpty() || !ids.add(episodeId)) continue;
                series.episodes.add(new StoredEpisode(episodeId, normalize(string(episode, "title")), state(string(episode, "state")), reason(string(episode, "reason"))));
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
            JsonArray episodes = new JsonArray();
            for (StoredEpisode episode : series.episodes) {
                JsonObject item = new JsonObject();
                item.addProperty("id", episode.id);
                item.addProperty("title", episode.title);
                item.addProperty("state", episode.state.name());
                // Additive and optional: older payloads have no reason, and a reader that does
                // not know the code must fall back to the generic skip label rather than fail.
                if (episode.reason != null) item.addProperty("reason", episode.reason.name());
                episodes.add(item);
            }
            object.add("episodes", episodes);
            array.add(object);
        }
        root.add("series", array);
        return root.toString();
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
        long order;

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

        StoredEpisode(String id, String title, State state, @Nullable Reason reason) {
            this.id = id;
            this.title = title;
            this.state = state;
            this.reason = state == State.SKIPPED ? reason : null;
        }
    }
}
