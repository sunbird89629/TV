package com.fongmi.download;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Durable discovery reminders for followed series, stored independently from the follow library
 * and from media3 download state.
 *
 * <p>Each exact episode keeps two independent pending flags: one for the in-app home prompt and
 * one for the Android system notification. Delivering either entry point clears only its own flag;
 * discovering the same episode again never resets either flag. The persisted payload contains no
 * subscription URL, episode link, token or header.</p>
 *
 * <p>Writes update the process-wide SharedPreferences snapshot synchronously and hand the disk
 * flush to {@link android.content.SharedPreferences.Editor#apply()}, so dedupe and click routing
 * see the new state immediately without a main-thread fsync. The framework flushes pending
 * writes on lifecycle boundaries, keeping durable state crash-safe.</p>
 */
public final class OfflineFollowReminderStore {

    private static final String PREFS = "offline_follow_reminders";
    private static final String KEY = "reminders";
    private static final int VERSION = 1;
    private static final Object LOCK = new Object();
    private static String cachedPayload;
    private static List<OfflineFollowReminder> cachedReminders;

    private final SharedPreferences preferences;

    public OfflineFollowReminderStore(Context context) {
        Context required = Objects.requireNonNull(context, "context");
        Context application = required.getApplicationContext();
        this.preferences = (application == null ? required : application)
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public List<OfflineFollowReminder> list() {
        synchronized (LOCK) {
            return Collections.unmodifiableList(new ArrayList<>(read()));
        }
    }

    @Nullable
    public OfflineFollowReminder find(@Nullable String id) {
        String key = clean(id);
        if (key.isEmpty()) return null;
        synchronized (LOCK) {
            for (OfflineFollowReminder item : read()) {
                if (item.id().equals(key)) return item;
            }
        }
        return null;
    }

    public List<OfflineFollowReminder> pendingHome() {
        synchronized (LOCK) {
            return OfflineFollowReminderRules.pendingHome(read());
        }
    }

    public List<OfflineFollowReminder> pendingSystem() {
        synchronized (LOCK) {
            return OfflineFollowReminderRules.pendingSystem(read());
        }
    }

    /** Adds discovered entries with per-episode dedupe; returns how many were actually new. */
    public int recordDiscovered(@Nullable List<OfflineFollowReminder> discovered) {
        if (discovered == null || discovered.isEmpty()) return 0;
        synchronized (LOCK) {
            String before = readRaw();
            List<OfflineFollowReminder> existing = decode(before);
            OfflineFollowReminderRules.MergeResult merged =
                    OfflineFollowReminderRules.mergeDiscovered(existing, discovered);
            if (merged.added().isEmpty()) return 0;
            persist(before, encode(merged.all()));
            return merged.added().size();
        }
    }

    public boolean markHomeDelivered(@Nullable Collection<String> ids) {
        return markDelivered(ids, true);
    }

    public boolean markSystemDelivered(@Nullable Collection<String> ids) {
        return markDelivered(ids, false);
    }

    private boolean markDelivered(@Nullable Collection<String> ids, boolean home) {
        if (ids == null || ids.isEmpty()) return false;
        List<String> wanted = new ArrayList<>();
        for (String id : ids) {
            String key = clean(id);
            if (!key.isEmpty()) wanted.add(key);
        }
        if (wanted.isEmpty()) return false;
        synchronized (LOCK) {
            String before = readRaw();
            List<OfflineFollowReminder> existing = decode(before);
            List<OfflineFollowReminder> updated =
                    OfflineFollowReminderRules.markDelivered(existing, wanted, home);
            String after = encode(updated);
            if (Objects.equals(before, after)) return false;
            return persist(before, after);
        }
    }

    private String readRaw() {
        return preferences.getString(KEY, "");
    }

    private boolean persist(String before, String after) {
        if (Objects.equals(before, after)) return false;
        preferences.edit().putString(KEY, after).apply();
        cachedPayload = after;
        cachedReminders = null;
        return true;
    }

    private List<OfflineFollowReminder> read() {
        String payload = readRaw();
        if (cachedReminders != null && Objects.equals(cachedPayload, payload)) {
            return cachedReminders;
        }
        List<OfflineFollowReminder> decoded = decode(payload);
        cachedPayload = payload;
        cachedReminders = decoded;
        return decoded;
    }

    static String encode(List<OfflineFollowReminder> reminders) {
        JsonObject root = new JsonObject();
        root.addProperty("v", VERSION);
        JsonArray array = new JsonArray();
        if (reminders != null) {
            for (OfflineFollowReminder item : reminders) {
                if (item == null || !item.hasId()) continue;
                JsonObject object = new JsonObject();
                object.addProperty("id", item.id());
                object.addProperty("followId", item.followId());
                object.addProperty("title", item.title());
                object.addProperty("episodeName", item.episodeName());
                object.addProperty("siteKey", item.siteKey());
                object.addProperty("vodId", item.vodId());
                object.addProperty("lineKey", item.lineKey());
                object.addProperty("lineLabel", item.lineLabel());
                object.addProperty("qualityName", item.qualityName());
                object.addProperty("qualityPosition", item.qualityPosition());
                if (item.builtin()) object.addProperty("builtin", true);
                if (item.useParse()) object.addProperty("useParse", true);
                object.addProperty("subscriptionFingerprint", item.subscriptionFingerprint());
                object.addProperty("discoveredAt", item.discoveredAt());
                if (item.homePending()) object.addProperty("homePending", true);
                if (item.systemPending()) object.addProperty("systemPending", true);
                array.add(object);
            }
        }
        root.add("reminders", array);
        return root.toString();
    }

    static List<OfflineFollowReminder> decode(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        try {
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) return List.of();
            JsonObject root = parsed.getAsJsonObject();
            JsonElement array = root.get("reminders");
            if (array == null || !array.isJsonArray()) return List.of();
            List<OfflineFollowReminder> result = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (JsonElement element : array.getAsJsonArray()) {
                if (!element.isJsonObject()) continue;
                JsonObject object = element.getAsJsonObject();
                OfflineFollowReminder item = decodeItem(object);
                if (item == null || !seen.add(item.id())) continue;
                result.add(item);
            }
            return List.copyOf(result);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    @Nullable
    private static OfflineFollowReminder decodeItem(JsonObject object) {
        String id = string(object, "id");
        if (id.isEmpty()) return null;
        return new OfflineFollowReminder(id, string(object, "followId"),
                string(object, "title"), string(object, "episodeName"),
                string(object, "siteKey"), string(object, "vodId"),
                string(object, "lineKey"), string(object, "lineLabel"),
                string(object, "qualityName"), (int) number(object, "qualityPosition", 0),
                bool(object, "builtin", false), bool(object, "useParse", false),
                string(object, "subscriptionFingerprint"), number(object, "discoveredAt", 0),
                bool(object, "homePending", false), bool(object, "systemPending", false));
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
}
