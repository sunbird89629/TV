package com.fongmi.diagnostics;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

public class ErrorConfigTest {

    @Test
    public void defaultsEnableEverything() {
        Map<String, Boolean> values = new HashMap<>();
        ErrorConfig config = new ErrorConfig(new ErrorConfig.Backend() {
            @Override
            public boolean getBoolean(String key, boolean defaultValue) {
                return values.getOrDefault(key, defaultValue);
            }

            @Override
            public void putBoolean(String key, boolean value) {
                values.put(key, value);
            }
        });

        assertTrue(config.isMasterEnabled());
        for (String category : ErrorConfig.CATEGORIES) {
            assertTrue(config.isCategoryEnabled(category));
            assertTrue(config.isRecordingEnabled(category));
        }
        assertFalse(config.isRecordingEnabled("unknown"));
    }

    @Test
    public void masterAndCategorySwitchesGateRecording() {
        Map<String, Boolean> values = new HashMap<>();
        ErrorConfig config = new ErrorConfig(new ErrorConfig.Backend() {
            @Override
            public boolean getBoolean(String key, boolean defaultValue) {
                return values.getOrDefault(key, defaultValue);
            }

            @Override
            public void putBoolean(String key, boolean value) {
                values.put(key, value);
            }
        });

        config.setCategoryEnabled(Diagnostics.CATEGORY_SPIDER, false);
        assertFalse(config.isRecordingEnabled(Diagnostics.CATEGORY_SPIDER));
        assertTrue(config.isRecordingEnabled(Diagnostics.CATEGORY_PLAYER));

        config.setCategoryEnabled(Diagnostics.CATEGORY_SPIDER, true);
        config.setMasterEnabled(false);
        assertFalse(config.isRecordingEnabled(Diagnostics.CATEGORY_PLAYER));
        assertFalse(config.isRecordingEnabled(Diagnostics.CATEGORY_SPIDER));
        assertTrue(config.isCategoryEnabled(Diagnostics.CATEGORY_SPIDER));

        config.setCategoryEnabled("bogus", false);
        assertFalse(config.isCategoryEnabled("bogus"));
    }
}
