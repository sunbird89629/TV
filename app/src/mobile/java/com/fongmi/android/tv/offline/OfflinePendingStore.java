package com.fongmi.android.tv.offline;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Parcel;
import android.util.Base64;

import androidx.annotation.Nullable;
import androidx.media3.exoplayer.offline.DownloadRequest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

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
}
