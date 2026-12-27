package com.fongmi.download;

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
    private static final String RESTART = "restart:";
    /**
     * Durable exception for one episode that the user individually resumed or restarted while
     * its whole group was paused. It is consulted when reconciling Media3 stop reasons, so the
     * selected episode stays active across a process restart while every sibling keeps the
     * whole-group stop reason. Whole-group pause and resume clear it.
     */
    private static final String RELEASED = "released:";

    private final SharedPreferences preferences;

    OfflinePendingStore(Context context) {
        this.preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    void put(DownloadRequest request) {
        String value = encode(request);
        if (value == null) return;
        preferences.edit().putString(key(request.id), value)
                .remove(restartKey(request.id)).commit();
    }

    /**
     * Journals an explicit paused-episode restart with its own flag. Recovery must remove the
     * old record and sweep its cache prefix even though the replacement request has the same
     * source and id, so a crash before removal cannot continue the partial progress.
     */
    void putRestart(DownloadRequest request, boolean releasedFromGroupPause) {
        if (request == null) return;
        String value = encode(request);
        // One synchronous commit ties the restart journal to the selected episode's pause
        // decision. A process stop before removal still restarts only this id, and a process
        // stop before the add still keeps the same single-episode group-pause exception.
        SharedPreferences.Editor changes = preferences.edit()
                .putBoolean(pausedKey(request.id), false)
                .putBoolean(releasedKey(request.id), releasedFromGroupPause);
        if (value != null) {
            changes.putString(key(request.id), value)
                    .putBoolean(restartKey(request.id), true);
        }
        changes.commit();
    }

    @Nullable
    private static String encode(@Nullable DownloadRequest request) {
        if (request == null) return null;
        Parcel parcel = Parcel.obtain();
        try {
            request.writeToParcel(parcel, 0);
            return Base64.encodeToString(parcel.marshall(), Base64.NO_WRAP);
        } catch (RuntimeException ignored) {
            // The in-memory operation can still proceed. The journal is only a crash safety net.
            return null;
        } finally {
            parcel.recycle();
        }
    }

    void remove(@Nullable String id) {
        if (id == null) return;
        preferences.edit().remove(key(id)).remove(restartKey(id)).commit();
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
            changes.putBoolean(removedKey(id), true).remove(key(id)).remove(pausedKey(id))
                    .remove(restartKey(id)).remove(releasedKey(id));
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

    /**
     * Persists the individual pause state and whole-group pause exception in one commit. Resume
     * and pause write both flags before asking Media3 to change its stop reason, so restart
     * reconciliation observes one consistent decision.
     */
    void setEpisodePauseState(String id, boolean singlePaused, boolean releasedFromGroupPause) {
        String paused = pausedKey(id);
        String released = releasedKey(id);
        boolean hasPaused = preferences.contains(paused);
        boolean currentPaused = preferences.getBoolean(paused, false);
        boolean currentReleased = preferences.getBoolean(released, false);
        if (hasPaused && currentPaused == singlePaused && currentReleased == releasedFromGroupPause) return;
        preferences.edit().putBoolean(paused, singlePaused)
                .putBoolean(released, releasedFromGroupPause).commit();
    }

    boolean isSinglePaused(String id, boolean indexPaused) {
        return preferences.getBoolean(pausedKey(id), indexPaused);
    }

    boolean isReleasedFromGroupPause(@Nullable String id) {
        return id != null && preferences.getBoolean(releasedKey(id), false);
    }

    void setReleasedFromGroupPause(@Nullable String id, boolean releasedFromGroupPause) {
        if (id == null) return;
        String key = releasedKey(id);
        if (preferences.getBoolean(key, false) == releasedFromGroupPause) return;
        if (releasedFromGroupPause) preferences.edit().putBoolean(key, true).commit();
        else preferences.edit().remove(key).commit();
    }

    /** Clears every selected-episode exception with one commit when a whole group resumes. */
    void clearReleasedFromGroupPause(@Nullable Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        SharedPreferences.Editor changes = null;
        Set<String> seen = new HashSet<>();
        for (String id : ids) {
            if (id == null || !seen.add(id) || !isReleasedFromGroupPause(id)) continue;
            if (changes == null) changes = preferences.edit();
            changes.remove(releasedKey(id));
        }
        if (changes != null) changes.commit();
    }

    boolean isRestart(@Nullable String id) {
        return id != null && preferences.getBoolean(restartKey(id), false);
    }

    /** Keeps the request journal until the add settles, but the restart itself is now applied. */
    void clearRestart(@Nullable String id) {
        if (id == null || !isRestart(id)) return;
        preferences.edit().remove(restartKey(id)).commit();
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

    private static String restartKey(String id) {
        return RESTART + OfflineKeys.idToken(id);
    }

    private static String releasedKey(String id) {
        return RELEASED + OfflineKeys.idToken(id);
    }
}
