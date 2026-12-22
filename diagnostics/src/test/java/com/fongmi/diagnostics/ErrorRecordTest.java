package com.fongmi.diagnostics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonObject;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

public class ErrorRecordTest {

    @Test
    public void jsonRoundTrip() {
        Map<String, String> details = new LinkedHashMap<>();
        details.put("site", "abc");
        details.put("action", "detail");
        ErrorRecord record = ErrorRecord.create("1-1", 1_700_000_000_000L, Diagnostics.CATEGORY_SPIDER,
                "site.call_failed", "boom", "main", "java.lang.IllegalStateException: boom\n\tat A.b(A.java:1)",
                details, "8.0.8 (808) mobile release", "Pixel 5 (Android 16, API 36)", "com.fongmi.android.tv",
                ErrorRecord.MAX_STACK_BYTES);

        JsonObject json = record.toJson();
        ErrorRecord parsed = ErrorRecord.fromJson(json);

        assertEquals(record.id, parsed.id);
        assertEquals(record.time, parsed.time);
        assertEquals(record.category, parsed.category);
        assertEquals(record.event, parsed.event);
        assertEquals(record.message, parsed.message);
        assertEquals(record.thread, parsed.thread);
        assertEquals(record.stack, parsed.stack);
        assertEquals(record.app, parsed.app);
        assertEquals(record.device, parsed.device);
        assertEquals(record.process, parsed.process);
        assertEquals(details, parsed.details);
    }

    @Test
    public void truncatesLongFields() {
        StringBuilder message = new StringBuilder();
        StringBuilder stack = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            message.append("中文abc");
            stack.append("line ").append(i).append('\n');
        }
        Map<String, String> details = new LinkedHashMap<>();
        for (int i = 0; i < 100; i++) {
            details.put("key" + i, "value-value-value-value-value-value-value-value-value-" + i);
        }
        ErrorRecord record = ErrorRecord.create("1-2", 1_700_000_000_000L, Diagnostics.CATEGORY_CRASH,
                "crash.uncaught", message.toString(), "main", stack.toString(), details,
                "app", "device", "process", ErrorRecord.MAX_STACK_BYTES);

        assertTrue(record.message.getBytes(StandardCharsets.UTF_8).length <= ErrorRecord.MAX_MESSAGE_BYTES);
        assertTrue(record.message.endsWith("truncated]"));
        assertTrue(record.stack.getBytes(StandardCharsets.UTF_8).length <= ErrorRecord.MAX_STACK_BYTES);
        int total = 0;
        for (Map.Entry<String, String> entry : record.details.entrySet()) {
            total += entry.getKey().getBytes(StandardCharsets.UTF_8).length;
            total += entry.getValue().getBytes(StandardCharsets.UTF_8).length;
            assertTrue(entry.getValue().getBytes(StandardCharsets.UTF_8).length <= ErrorRecord.MAX_DETAIL_VALUE_BYTES);
        }
        assertTrue(total <= ErrorRecord.MAX_DETAILS_BYTES);
        assertTrue(record.details.size() < details.size());
    }

    @Test
    public void formatsThrowableCauseChain() {
        RuntimeException error = new RuntimeException("outer", new IllegalStateException("inner"));
        String stack = ErrorRecord.formatThrowable(error);
        assertTrue(stack.contains("RuntimeException: outer"));
        assertTrue(stack.contains("Caused by: java.lang.IllegalStateException: inner"));
        assertTrue(ErrorRecord.messageOf(error).contains("RuntimeException: outer"));
    }

    @Test
    public void textAndFingerprintUseStableFields() {
        ErrorRecord record = ErrorRecord.create("1-3", 1_700_000_000_000L, Diagnostics.CATEGORY_OFFLINE,
                "offline.download.failed", "download failed", "worker", "at com.example.A.b(A.java:1)",
                Map.of("reason", "TRANSFER_FAILED"), "app", "device", "process", ErrorRecord.MAX_STACK_BYTES);
        String text = record.toText();
        assertTrue(text.contains("[offline] offline.download.failed"));
        assertTrue(text.contains("message: download failed"));
        assertTrue(text.contains("reason=TRANSFER_FAILED"));
        assertTrue(record.fingerprint().contains("offline.download.failed"));
        assertTrue(record.fingerprint().contains("download failed"));
    }
}
