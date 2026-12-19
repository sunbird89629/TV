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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Durable library of followed series.
 *
 * <p>One record per download group ({@link DownloadTarget#getGroupId()}): the original source
 * identity, check frequency, automatic-check flag, the known episode snapshot used to detect new
 * episodes, and the outcome of the latest check. Only a closed reason code is persisted for a
 * failed check; the subscription URL itself is stored as a one-way fingerprint.</p>
 *
 * <p>Writes are serialized with a process-wide lock and a synchronous commit, so a background
 * check and a foreground screen can hold their own instance and still observe each other.</p>
 */
public final class OfflineFollowStore {

    public enum Reason {
        SOURCE_CHANGED, LINE_CHANGED, SOURCE_UNAVAILABLE, NETWORK, PREPARATION_FAILED
    }

    /** One known episode at the time of the last successful check. */
    public record KnownEpisode(String key, String name) {

        public KnownEpisode {
            key = clean(key);
            name = clean(name);
        }
    }

    /** One episode added to the download queue by an earlier check. */
    public record AddedEpisode(String id, String name) {

        public AddedEpisode {
            id = clean(id);
            name = clean(name);
        }
    }

    public record Follow(String id, String title, String siteKey, String vodId, String lineKey,
                         String lineLabel, String qualityName, int qualityPosition, boolean builtin,
                         boolean useParse, String subscriptionFingerprint, int frequencyHours,
                         boolean autoCheck, long createdAt, long lastCheckAt, long lastSuccessAt,
                         @Nullable Reason lastError, List<KnownEpisode> known, String latestName,
                         List<AddedEpisode> lastAdded) {

        public Follow {
            id = clean(id);
            title = clean(title);
            siteKey = clean(siteKey);
            vodId = clean(vodId);
            lineKey = clean(lineKey);
            lineLabel = clean(lineLabel);
            qualityName = clean(qualityName);
            qualityPosition = Math.max(0, qualityPosition);
            subscriptionFingerprint = clean(subscriptionFingerprint);
            frequencyHours = OfflineFollowRules.normalizeFrequency(frequencyHours);
            known = immutableKnown(known);
            latestName = clean(latestName);
            lastAdded = immutableAdded(lastAdded);
        }

        public Follow withFrequency(int hours) {
            return new Follow(id, title, siteKey, vodId, lineKey, lineLabel, qualityName,
                    qualityPosition, builtin, useParse, subscriptionFingerprint,
                    OfflineFollowRules.normalizeFrequency(hours), autoCheck, createdAt, lastCheckAt,
                    lastSuccessAt, lastError, known, latestName, lastAdded);
        }

        public Follow withAutoCheck(boolean value) {
            return new Follow(id, title, siteKey, vodId, lineKey, lineLabel, qualityName,
                    qualityPosition, builtin, useParse, subscriptionFingerprint, frequencyHours,
                    value, createdAt, lastCheckAt, lastSuccessAt, lastError, known, latestName,
                    lastAdded);
        }

        public Follow withSuccess(@Nullable String freshTitle, @Nullable String freshLineLabel,
                                  List<KnownEpisode> freshKnown, String freshLatestName,
                                  @Nullable List<AddedEpisode> freshAdded, long now) {
            String nextTitle = clean(freshTitle).isEmpty() ? title : clean(freshTitle);
            String nextLine = clean(freshLineLabel).isEmpty() ? lineLabel : clean(freshLineLabel);
            return new Follow(id, nextTitle, siteKey, vodId, lineKey, nextLine, qualityName,
                    qualityPosition, builtin, useParse, subscriptionFingerprint, frequencyHours,
                    autoCheck, createdAt, now, now, null, freshKnown, freshLatestName,
                    freshAdded == null || freshAdded.isEmpty() ? lastAdded : freshAdded);
        }

        public Follow withFailure(Reason reason, long now) {
            return new Follow(id, title, siteKey, vodId, lineKey, lineLabel, qualityName,
                    qualityPosition, builtin, useParse, subscriptionFingerprint, frequencyHours,
                    autoCheck, createdAt, now, lastSuccessAt, reason, known, latestName, lastAdded);
        }
    }

    public interface Listener {
        void onFollowChanged();
    }

    private static final String PREFS = "offline_follow_library";
    private static final String KEY = "library";
    private static final int VERSION = 1;
    private static final Object LOCK = new Object();
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    @Nullable
    private static volatile Handler mainHandler;
    private static String cachedPayload;
    private static Library cachedLibrary;

    private final SharedPreferences preferences;

    public OfflineFollowStore(Context context) {
        Context required = Objects.requireNonNull(context, "context");
        Context application = required.getApplicationContext();
        this.preferences = (application == null ? required : application)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String fingerprint(@Nullable String value) {
        return OfflineSeriesStore.fingerprint(value);
    }

    /** Immutable snapshot, newest follow first. */
    public List<Follow> list() {
        synchronized (LOCK) {
            Library library = readLibrary();
            return Collections.unmodifiableList(new ArrayList<>(library.follows));
        }
    }

    @Nullable
    public Follow find(@Nullable String id) {
        String key = clean(id);
        if (key.isEmpty()) return null;
        synchronized (LOCK) {
            return readLibrary().find(key);
        }
    }

    public boolean isFollowing(@Nullable String id) {
        return find(id) != null;
    }

    /**
     * Creates or replaces the follow for the candidate's download group, snapshotting its current
     * episodes as known and scheduling the next check one frequency from now.
     */
    @Nullable
    public Follow follow(@Nullable OfflineFollowCandidate candidate, int frequencyHours) {
        if (candidate == null || candidate.episodes().isEmpty()) return null;
        String groupId = candidate.groupId();
        if (groupId == null) return null;
        List<KnownEpisode> known = knownFromCandidate(candidate);
        if (known.isEmpty()) return null;
        long now = System.currentTimeMillis();
        String latest = OfflineFollowRules.latestName(ruleEpisodes(known));
        Follow created = new Follow(groupId, candidate.title(), candidate.siteKey(),
                candidate.vodId(), candidate.lineKey(), candidate.lineLabel(),
                candidate.qualityName(), candidate.qualityPosition(), candidate.builtin(),
                candidate.useParse(), fingerprint(candidate.subscriptionUrl()),
                OfflineFollowRules.normalizeFrequency(frequencyHours), true, now, now, now,
                null, known, latest, List.of());
        boolean changed;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            library.follows.removeIf(item -> item.id().equals(created.id()));
            library.follows.add(0, created);
            changed = persist(before, encode(library));
        }
        if (changed) notifyListeners();
        return created;
    }

    public boolean updateFrequency(@Nullable String id, int frequencyHours) {
        String key = clean(id);
        if (key.isEmpty()) return false;
        int hours = OfflineFollowRules.normalizeFrequency(frequencyHours);
        boolean changed = false;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            Follow current = library.find(key);
            if (current != null && current.frequencyHours() != hours) {
                library.replace(current.withFrequency(hours));
                changed = persist(before, encode(library));
            }
        }
        if (changed) notifyListeners();
        return changed;
    }

    public boolean setAutoCheck(@Nullable String id, boolean autoCheck) {
        String key = clean(id);
        if (key.isEmpty()) return false;
        boolean changed = false;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            Follow current = library.find(key);
            if (current != null && current.autoCheck() != autoCheck) {
                library.replace(current.withAutoCheck(autoCheck));
                changed = persist(before, encode(library));
            }
        }
        if (changed) notifyListeners();
        return changed;
    }

    public boolean remove(@Nullable String id) {
        String key = clean(id);
        if (key.isEmpty()) return false;
        boolean changed;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            changed = library.follows.removeIf(item -> item.id().equals(key));
            if (changed) changed = persist(before, encode(library));
        }
        if (changed) notifyListeners();
        return changed;
    }

    /**
     * Records a successful check. The known snapshot always advances to the fetched episodes; the
     * last-added list only changes when the check found new episodes.
     */
    public boolean recordSuccess(@Nullable String id, @Nullable String freshTitle,
                                 @Nullable String freshLineLabel, List<FollowSource.Episode> fetched,
                                 List<AddedEpisode> added, long now) {
        String key = clean(id);
        if (key.isEmpty() || fetched == null || fetched.isEmpty()) return false;
        List<KnownEpisode> known = knownFromFetched(fetched);
        String latest = OfflineFollowRules.latestName(ruleEpisodes(known));
        boolean changed = false;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            Follow current = library.find(key);
            if (current != null) {
                library.replace(current.withSuccess(freshTitle, freshLineLabel, known, latest, added, now));
                changed = persist(before, encode(library));
            }
        }
        if (changed) notifyListeners();
        return changed;
    }

    public boolean recordFailure(@Nullable String id, Reason reason, long now) {
        String key = clean(id);
        if (key.isEmpty()) return false;
        boolean changed = false;
        synchronized (LOCK) {
            String before = read();
            Library library = decode(before);
            Follow current = library.find(key);
            if (current != null) {
                library.replace(current.withFailure(reason == null ? Reason.NETWORK : reason, now));
                changed = persist(before, encode(library));
            }
        }
        if (changed) notifyListeners();
        return changed;
    }

    public void addListener(Listener listener) {
        if (listener != null && !LISTENERS.contains(listener)) LISTENERS.add(listener);
    }

    public void removeListener(Listener listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    private static List<KnownEpisode> knownFromCandidate(OfflineFollowCandidate candidate) {
        Map<String, KnownEpisode> unique = new LinkedHashMap<>();
        for (OfflineFollowCandidate.Episode episode : candidate.episodes()) {
            DownloadTarget target = episode.target();
            String key = target.getEpisodeKey();
            if (key.isEmpty()) continue;
            String name = target.getEpisodeName().isEmpty() ? key : target.getEpisodeName();
            unique.putIfAbsent(key, new KnownEpisode(key, name));
        }
        return List.copyOf(unique.values());
    }

    private static List<KnownEpisode> knownFromFetched(List<FollowSource.Episode> fetched) {
        Map<String, KnownEpisode> unique = new LinkedHashMap<>();
        for (FollowSource.Episode episode : fetched) {
            if (episode == null || episode.id().isEmpty()) continue;
            String name = episode.name().isEmpty() ? episode.id() : episode.name();
            unique.putIfAbsent(episode.id(), new KnownEpisode(episode.id(), name));
        }
        return List.copyOf(unique.values());
    }

    private static List<OfflineFollowRules.Episode> ruleEpisodes(List<KnownEpisode> episodes) {
        List<OfflineFollowRules.Episode> result = new ArrayList<>(episodes.size());
        for (KnownEpisode episode : episodes) {
            result.add(new OfflineFollowRules.Episode(episode.key(), episode.name()));
        }
        return result;
    }

    private String read() {
        return preferences.getString(KEY, "");
    }

    private boolean persist(String before, String after) {
        if (Objects.equals(before, after)) return false;
        return preferences.edit().putString(KEY, after).commit();
    }

    private Library readLibrary() {
        String payload = read();
        Library library = cachedLibrary;
        if (cachedLibrary == null || !Objects.equals(cachedPayload, payload)) {
            library = decode(payload);
            cachedPayload = payload;
            cachedLibrary = library;
        }
        return library;
    }

    private void notifyListeners() {
        if (LISTENERS.isEmpty()) return;
        if (Looper.myLooper() == Looper.getMainLooper()) dispatchListeners();
        else mainHandler().post(OfflineFollowStore::dispatchListeners);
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
                listener.onFollowChanged();
            } catch (RuntimeException ignored) {
                // One broken screen must not stop the others.
            }
        }
    }

    private static Library decode(@Nullable String raw) {
        Library library = new Library();
        if (raw == null || raw.isEmpty()) return library;
        try {
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) return library;
            JsonObject root = parsed.getAsJsonObject();
            JsonElement follows = root.get("follows");
            if (follows == null || !follows.isJsonArray()) return library;
            for (JsonElement element : follows.getAsJsonArray()) {
                if (!element.isJsonObject()) continue;
                Follow follow = decodeFollow(element.getAsJsonObject());
                if (follow == null || library.find(follow.id()) != null) continue;
                library.follows.add(follow);
            }
            return library;
        } catch (RuntimeException ignored) {
            return new Library();
        }
    }

    @Nullable
    private static Follow decodeFollow(JsonObject object) {
        String id = string(object, "id");
        if (id.isEmpty()) return null;
        List<KnownEpisode> known = new ArrayList<>();
        JsonElement knownArray = object.get("known");
        if (knownArray != null && knownArray.isJsonArray()) {
            for (JsonElement element : knownArray.getAsJsonArray()) {
                if (!element.isJsonObject()) continue;
                JsonObject item = element.getAsJsonObject();
                String key = string(item, "key");
                if (key.isEmpty()) continue;
                known.add(new KnownEpisode(key, string(item, "name")));
            }
        }
        List<AddedEpisode> added = new ArrayList<>();
        JsonElement addedArray = object.get("lastAdded");
        if (addedArray != null && addedArray.isJsonArray()) {
            for (JsonElement element : addedArray.getAsJsonArray()) {
                if (!element.isJsonObject()) continue;
                JsonObject item = element.getAsJsonObject();
                String addedId = string(item, "id");
                if (addedId.isEmpty()) continue;
                added.add(new AddedEpisode(addedId, string(item, "name")));
            }
        }
        return new Follow(id, string(object, "title"), string(object, "siteKey"),
                string(object, "vodId"), string(object, "lineKey"), string(object, "lineLabel"),
                string(object, "qualityName"), (int) number(object, "qualityPosition", 0),
                bool(object, "builtin", false), bool(object, "useParse", false),
                string(object, "subscriptionFingerprint"), (int) number(object, "frequencyHours",
                        OfflineFollowRules.DEFAULT_FREQUENCY_HOURS),
                bool(object, "autoCheck", true), number(object, "createdAt", 0),
                number(object, "lastCheckAt", 0), number(object, "lastSuccessAt", 0),
                reason(string(object, "lastError")), known, string(object, "latestName"), added);
    }

    private static String encode(Library library) {
        JsonObject root = new JsonObject();
        root.addProperty("v", VERSION);
        JsonArray array = new JsonArray();
        for (Follow follow : library.follows) {
            JsonObject object = new JsonObject();
            object.addProperty("id", follow.id());
            object.addProperty("title", follow.title());
            object.addProperty("siteKey", follow.siteKey());
            object.addProperty("vodId", follow.vodId());
            object.addProperty("lineKey", follow.lineKey());
            object.addProperty("lineLabel", follow.lineLabel());
            object.addProperty("qualityName", follow.qualityName());
            object.addProperty("qualityPosition", follow.qualityPosition());
            if (follow.builtin()) object.addProperty("builtin", true);
            if (follow.useParse()) object.addProperty("useParse", true);
            object.addProperty("subscriptionFingerprint", follow.subscriptionFingerprint());
            object.addProperty("frequencyHours", follow.frequencyHours());
            object.addProperty("autoCheck", follow.autoCheck());
            object.addProperty("createdAt", follow.createdAt());
            object.addProperty("lastCheckAt", follow.lastCheckAt());
            object.addProperty("lastSuccessAt", follow.lastSuccessAt());
            if (follow.lastError() != null) object.addProperty("lastError", follow.lastError().name());
            JsonArray known = new JsonArray();
            for (KnownEpisode episode : follow.known()) {
                JsonObject item = new JsonObject();
                item.addProperty("key", episode.key());
                if (!episode.name().isEmpty()) item.addProperty("name", episode.name());
                known.add(item);
            }
            object.add("known", known);
            if (!follow.latestName().isEmpty()) object.addProperty("latestName", follow.latestName());
            if (!follow.lastAdded().isEmpty()) {
                JsonArray added = new JsonArray();
                for (AddedEpisode episode : follow.lastAdded()) {
                    JsonObject item = new JsonObject();
                    item.addProperty("id", episode.id());
                    if (!episode.name().isEmpty()) item.addProperty("name", episode.name());
                    added.add(item);
                }
                object.add("lastAdded", added);
            }
            array.add(object);
        }
        root.add("follows", array);
        return root.toString();
    }

    @Nullable
    private static Reason reason(String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            return Reason.valueOf(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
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

    private static String clean(@Nullable String value) {
        return value == null ? "" : value.trim();
    }

    private static List<KnownEpisode> immutableKnown(@Nullable List<KnownEpisode> values) {
        if (values == null || values.isEmpty()) return List.of();
        List<KnownEpisode> copy = new ArrayList<>(values.size());
        for (KnownEpisode value : values) {
            if (value != null && !value.key().isEmpty()) copy.add(value);
        }
        return List.copyOf(copy);
    }

    private static List<AddedEpisode> immutableAdded(@Nullable List<AddedEpisode> values) {
        if (values == null || values.isEmpty()) return List.of();
        List<AddedEpisode> copy = new ArrayList<>(values.size());
        for (AddedEpisode value : values) {
            if (value != null && !value.id().isEmpty()) copy.add(value);
        }
        return List.copyOf(copy);
    }

    private static final class Library {
        final List<Follow> follows = new ArrayList<>();

        @Nullable
        Follow find(String id) {
            for (Follow follow : follows) {
                if (follow.id().equals(id)) return follow;
            }
            return null;
        }

        void replace(Follow updated) {
            for (int i = 0; i < follows.size(); i++) {
                if (follows.get(i).id().equals(updated.id())) {
                    follows.set(i, updated);
                    return;
                }
            }
        }
    }
}
