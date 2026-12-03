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

    public record Episode(String id, String title, State state) {

        public Episode {
            id = normalize(id);
            title = normalize(title);
            state = state == null ? State.PENDING : state;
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
        if (seriesId == null || episodeId == null || state == null) return;
        String id = normalize(seriesId);
        String episode = normalize(episodeId);
        if (id.isEmpty() || episode.isEmpty()) return;
        boolean changed;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            changed = update(library, id, episode, state);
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
                    episodes.add(new Episode(episode.id, episode.title, episode.state));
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
            if (state == State.PENDING && old != null && isTerminal(old.state)) {
                // A retry resubmission is not proof that the earlier failure was resolved. Keep
                // the terminal bookkeeping until the producer reports the specific new state.
                state = old.state;
            }
            merged.add(new StoredEpisode(episode.id(), title, state));
        }
        for (StoredEpisode old : target.episodes) {
            if (!seen.contains(old.id)) merged.add(old);
        }
        target.episodes = merged;
    }

    private static boolean update(Library library, String seriesId, String episodeId, State state) {
        StoredSeries target = library.find(seriesId);
        if (target == null) return false;
        for (StoredEpisode episode : target.episodes) {
            if (!episode.id.equals(episodeId)) continue;
            if (episode.state == state) return false;
            episode.state = state;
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
                series.episodes.add(new StoredEpisode(episodeId, normalize(string(episode, "title")), state(string(episode, "state"))));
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

        StoredEpisode(String id, String title, State state) {
            this.id = id;
            this.title = title;
            this.state = state;
        }
    }
}
