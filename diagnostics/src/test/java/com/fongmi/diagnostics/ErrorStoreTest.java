package com.fongmi.diagnostics;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class ErrorStoreTest {

    private static final long BASE_TIME = 1_700_000_000_000L;

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static ErrorRecord record(long time, String message) {
        return record(time, Diagnostics.CATEGORY_OFFLINE, "offline.test", message);
    }

    private static ErrorRecord record(long time, String category, String event, String message) {
        return ErrorRecord.create(time + "-1", time, category, event, message, "main",
                "java.lang.RuntimeException: " + message + "\n\tat A.b(A.java:1)",
                Map.of("k", "v"), "8.0.8 (808) mobile release", "Pixel 5 (Android 16, API 36)",
                "com.fongmi.android.tv", ErrorRecord.MAX_STACK_BYTES);
    }

    @Test
    public void appendReadsBackNewestFirstAndStats() throws Exception {
        File dir = temp.newFolder("store");
        ErrorStore store = new ErrorStore(dir, System::currentTimeMillis, 7, ErrorStore.DEFAULT_MAX_BYTES,
                ErrorStore.DEFAULT_MAX_RECORDS, 30_000L);
        assertTrue(store.append(record(BASE_TIME, "first")));
        assertTrue(store.append(record(BASE_TIME + 1000, "second")));
        assertTrue(store.append(record(BASE_TIME + 2000, "third")));

        List<ErrorRecord> all = store.readAll();
        assertEquals(3, all.size());
        assertEquals("first", all.get(0).message);
        assertEquals("third", all.get(2).message);

        List<ErrorRecord> recent = store.recent(2);
        assertEquals(2, recent.size());
        assertEquals("third", recent.get(0).message);
        assertEquals("second", recent.get(1).message);

        ErrorStore.Stats stats = store.stats();
        assertEquals(3, stats.count());
        assertTrue(stats.bytes() > 0);
        assertTrue(new File(dir, "errors-20231114.jsonl").isFile());
    }

    @Test
    public void deduplicatesRepeatedFingerprintWithinWindow() throws Exception {
        File dir = temp.newFolder("dedupe");
        AtomicLong clock = new AtomicLong(1_000L);
        ErrorStore store = new ErrorStore(dir, clock::get, 7, ErrorStore.DEFAULT_MAX_BYTES,
                ErrorStore.DEFAULT_MAX_RECORDS, 30_000L);
        ErrorRecord first = record(BASE_TIME, "same");
        assertTrue(store.append(first));
        assertFalse(store.append(record(BASE_TIME + 1, "same")));
        clock.set(31_001L);
        assertTrue(store.append(first));
        assertEquals(2, store.readAll().size());
    }

    @Test
    public void prunesOldestDayFiles() throws Exception {
        File dir = temp.newFolder("files");
        ErrorStore store = new ErrorStore(dir, System::currentTimeMillis, 2, ErrorStore.DEFAULT_MAX_BYTES,
                ErrorStore.DEFAULT_MAX_RECORDS, 0L);
        long day = TimeUnit.DAYS.toMillis(1);
        assertTrue(store.append(record(BASE_TIME, "d1")));
        assertTrue(store.append(record(BASE_TIME + day, "d2")));
        assertTrue(store.append(record(BASE_TIME + 2 * day, "d3")));

        List<ErrorRecord> all = store.readAll();
        assertEquals(2, all.size());
        assertEquals("d2", all.get(0).message);
        assertEquals("d3", all.get(1).message);
        assertFalse(new File(dir, "errors-20231114.jsonl").exists());
    }

    @Test
    public void keepsNewestRecordsWhenSingleFileExceedsCount() throws Exception {
        File dir = temp.newFolder("records");
        ErrorStore store = new ErrorStore(dir, System::currentTimeMillis, 7, ErrorStore.DEFAULT_MAX_BYTES,
                3, 0L);
        for (int i = 0; i < 5; i++) {
            assertTrue(store.append(record(BASE_TIME + i, "r" + i)));
        }
        List<ErrorRecord> all = store.readAll();
        assertEquals(3, all.size());
        assertEquals("r2", all.get(0).message);
        assertEquals("r4", all.get(2).message);
    }

    @Test
    public void trimsSingleFileByBytes() throws Exception {
        File dir = temp.newFolder("bytes");
        ErrorStore store = new ErrorStore(dir, System::currentTimeMillis, 7, 1600L,
                ErrorStore.DEFAULT_MAX_RECORDS, 0L);
        for (int i = 0; i < 6; i++) {
            assertTrue(store.append(record(BASE_TIME + i, "payload-" + i)));
        }
        ErrorStore.Stats stats = store.stats();
        assertTrue(stats.bytes() <= 1600L);
        assertTrue(stats.count() >= 1 && stats.count() < 6);
        assertEquals("payload-5", store.recent(1).get(0).message);
    }

    @Test
    public void ignoresMalformedLines() throws Exception {
        File dir = temp.newFolder("malformed");
        ErrorStore store = new ErrorStore(dir, System::currentTimeMillis, 7, ErrorStore.DEFAULT_MAX_BYTES,
                ErrorStore.DEFAULT_MAX_RECORDS, 0L);
        assertTrue(store.append(record(BASE_TIME, "good")));
        File file = new File(dir, "errors-20231114.jsonl");
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            out.write("not-json\n".getBytes(StandardCharsets.UTF_8));
        }
        List<ErrorRecord> all = store.readAll();
        assertEquals(1, all.size());
        assertEquals("good", all.get(0).message);
    }

    @Test
    public void clearRemovesAllRecords() throws Exception {
        File dir = temp.newFolder("clear");
        ErrorStore store = new ErrorStore(dir, System::currentTimeMillis, 7, ErrorStore.DEFAULT_MAX_BYTES,
                ErrorStore.DEFAULT_MAX_RECORDS, 0L);
        assertTrue(store.append(record(BASE_TIME, "one")));
        assertTrue(store.stats().count() == 1);
        store.clear();
        assertEquals(0, store.stats().count());
        assertEquals(0L, store.stats().bytes());
        assertTrue(store.readAll().isEmpty());
        assertTrue(store.recent(10).isEmpty());
    }
}
