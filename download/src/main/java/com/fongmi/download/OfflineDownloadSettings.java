package com.fongmi.download;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * User-visible download preferences. Kept separate from download records so clearing the
 * downloads list does not reset the user's network or concurrency choices.
 */
public final class OfflineDownloadSettings {

    private static final String PREFS = "offline_download_settings";
    private static final String KEY_WIFI_ONLY = "wifi_only";
    private static final String KEY_MAX_PARALLEL = "max_parallel";
    private static final String KEY_FOLLOW_AUTO = "follow_auto_check";

    public static final int DEFAULT_MAX_PARALLEL = 2;
    public static final int MIN_MAX_PARALLEL = 1;
    public static final int MAX_MAX_PARALLEL = 5;

    private final SharedPreferences preferences;

    public static OfflineDownloadSettings get(Context context) {
        return new OfflineDownloadSettings(context.getApplicationContext());
    }

    private OfflineDownloadSettings(Context context) {
        preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean wifiOnly() {
        return preferences.getBoolean(KEY_WIFI_ONLY, false);
    }

    public void setWifiOnly(boolean wifiOnly) {
        preferences.edit().putBoolean(KEY_WIFI_ONLY, wifiOnly).apply();
    }

    public int maxParallel() {
        int value = preferences.getInt(KEY_MAX_PARALLEL, DEFAULT_MAX_PARALLEL);
        return Math.max(MIN_MAX_PARALLEL, Math.min(MAX_MAX_PARALLEL, value));
    }

    public void setMaxParallel(int value) {
        int clamped = Math.max(MIN_MAX_PARALLEL, Math.min(MAX_MAX_PARALLEL, value));
        preferences.edit().putInt(KEY_MAX_PARALLEL, clamped).apply();
    }

    public boolean followAutoCheck() {
        return preferences.getBoolean(KEY_FOLLOW_AUTO, true);
    }

    public void setFollowAutoCheck(boolean enabled) {
        preferences.edit().putBoolean(KEY_FOLLOW_AUTO, enabled).apply();
    }
}
