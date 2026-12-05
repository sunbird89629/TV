package com.fongmi.android.tv.offline;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Parcel;
import android.util.Base64;

import androidx.annotation.Nullable;
import androidx.media3.exoplayer.offline.DownloadRequest;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Small durable journal for refresh operations.
 *
 * <p>A refresh removes the old download and its cache namespace before the replacement request is
 * added. The request is marshalled here first with a synchronous commit, so a process death
 * between removal and add can be recovered on the next launch. The journal is app private and
 * never logged.</p>
 */
final class OfflinePendingStore {

    private static final String PREFS = "offline_downloads_pending";
    private static final String KEY = "request:";
    private static final String REMOVED = "removed:";
    private static final String PAUSED = "paused:";

    private final SharedPreferences preferences;

    OfflinePendingStore(Context context) {
        this.preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    void put(DownloadRequest request) {
        if (request == null) return;
        Parcel parcel = Parcel.obtain();
        try {
            request.writeToParcel(parcel, 0);
            String value = Base64.encodeToString(parcel.marshall(), Base64.NO_WRAP);
            preferences.edit().putString(key(request.id), value).commit();
        } catch (RuntimeException ignored) {
            // The in-memory operation can still proceed. The journal is only a crash safety net.
        } finally {
            parcel.recycle();
        }
    }

    void remove(@Nullable String id) {
        if (id == null) return;
        preferences.edit().remove(key(id)).commit();
    }

    /** Durable tombstone independent of whether the id ever appeared in a group. */
    void markRemoved(@Nullable String id) {
        if (id == null) return;
        markRemovedAll(Collections.singletonList(id));
    }

    /** Persists every tombstone with one synchronous commit instead of one commit per id. */
    void markRemovedAll(@Nullable Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        SharedPreferences.Editor changes = null;
        Set<String> seen = new HashSet<>();
        for (String id : ids) {
            if (id == null || !seen.add(id)) continue;
            if (changes == null) changes = preferences.edit();
            changes.putBoolean(removedKey(id), true).remove(key(id)).remove(pausedKey(id));
        }
        if (changes != null) changes.commit();
    }

    boolean isRemoved(@Nullable String id) {
        if (id == null) return false;
        return preferences.getBoolean(removedKey(id), false);
    }

    /** An explicit new download clears the tombstone; asynchronous restore never calls this. */
    void clearRemoved(@Nullable String id) {
        if (id != null && isRemoved(id)) preferences.edit().remove(removedKey(id)).commit();
    }

    void clearRemoved(Collection<String> ids) {
        SharedPreferences.Editor changes = null;
        for (String id : ids) {
            if (!isRemoved(id)) continue;
            if (changes == null) changes = preferences.edit();
            changes.remove(removedKey(id));
        }
        if (changes != null) changes.commit();
    }

    /** Persist the episode decision before the Media3 index receives its stop reason. */
    void setSinglePaused(String id, boolean paused) {
        String key = pausedKey(id);
        if (preferences.getBoolean(key, !paused) != paused) {
            preferences.edit().putBoolean(key, paused).commit();
        }
    }

    boolean isSinglePaused(String id, boolean indexPaused) {
        return preferences.getBoolean(pausedKey(id), indexPaused);
    }

    List<DownloadRequest> load() {
        Map<String, ?> values = preferences.getAll();
        if (values.isEmpty()) return Collections.emptyList();
        List<DownloadRequest> requests = new ArrayList<>();
        for (Map.Entry<String, ?> entry : values.entrySet()) {
            String name = entry.getKey();
            if (name == null || !name.startsWith(KEY) || !(entry.getValue() instanceof String)) continue;
            try {
                byte[] bytes = Base64.decode((String) entry.getValue(), Base64.NO_WRAP);
                Parcel parcel = Parcel.obtain();
                try {
                    parcel.unmarshall(bytes, 0, bytes.length);
                    parcel.setDataPosition(0);
                    DownloadRequest request = DownloadRequest.CREATOR.createFromParcel(parcel);
                    if (request != null) requests.add(request);
                } finally {
                    parcel.recycle();
                }
            } catch (RuntimeException ignored) {
                preferences.edit().remove(name).apply();
            }
        }
        return requests;
    }

    private static String key(String id) {
        return KEY + OfflineKeys.idToken(id);
    }

    private static String removedKey(String id) {
        return REMOVED + OfflineKeys.idToken(id);
    }

    private static String pausedKey(String id) {
        return PAUSED + OfflineKeys.idToken(id);
    }
}
