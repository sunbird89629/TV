package com.fongmi.diagnostics;

import java.util.Set;

/** Category switches persisted by the host; all categories are enabled by default. */
final class ErrorConfig {

    interface Backend {
        boolean getBoolean(String key, boolean defaultValue);

        void putBoolean(String key, boolean value);
    }

    static final String KEY_ENABLED = "enabled";
    static final Set<String> CATEGORIES = Set.of(
            Diagnostics.CATEGORY_CRASH,
            Diagnostics.CATEGORY_PLAYER,
            Diagnostics.CATEGORY_OFFLINE,
            Diagnostics.CATEGORY_SPIDER
    );

    private final Backend backend;

    ErrorConfig(Backend backend) {
        this.backend = backend;
    }

    boolean isMasterEnabled() {
        return backend.getBoolean(KEY_ENABLED, true);
    }

    void setMasterEnabled(boolean enabled) {
        backend.putBoolean(KEY_ENABLED, enabled);
    }

    boolean isCategoryEnabled(String category) {
        if (category == null || !CATEGORIES.contains(category)) return false;
        return backend.getBoolean(category, true);
    }

    void setCategoryEnabled(String category, boolean enabled) {
        if (category == null || !CATEGORIES.contains(category)) return;
        backend.putBoolean(category, enabled);
    }

    boolean isRecordingEnabled(String category) {
        return isMasterEnabled() && isCategoryEnabled(category);
    }
}
