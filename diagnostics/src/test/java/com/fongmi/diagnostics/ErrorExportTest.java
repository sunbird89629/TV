package com.fongmi.diagnostics;

import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

public class ErrorExportTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void formatContainsHeaderAndRecordsInOrder() {
        ErrorRecord first = ErrorRecord.create("1", 1_700_000_000_000L, Diagnostics.CATEGORY_PLAYER,
                "player.error", "first message", "main", "", Map.of(), "app", "device", "process",
                ErrorRecord.MAX_STACK_BYTES);
        ErrorRecord second = ErrorRecord.create("2", 1_700_000_001_000L, Diagnostics.CATEGORY_SPIDER,
                "site.call_failed", "second message", "worker", "", Map.of("site", "s1"), "app", "device",
                "process", ErrorRecord.MAX_STACK_BYTES);
        HostInfo host = new HostInfo("8.0.8", 808, "mobile", "release");

        String text = ErrorExport.format(List.of(first, second), host, "Pixel 5 (Android 16, API 36)", 1_700_000_002_000L);

        assertTrue(text.contains("FongMi TV diagnostics log"));
        assertTrue(text.contains("app: 8.0.8 (808) mobile release"));
        assertTrue(text.contains("device: Pixel 5 (Android 16, API 36)"));
        assertTrue(text.contains("records: 2"));
        assertTrue(text.indexOf("first message") < text.indexOf("second message"));
        assertTrue(text.contains("site=s1"));
    }

    @Test
    public void writesUtf8File() throws Exception {
        File out = new File(temp.newFolder("export"), "error-log.txt");
        ErrorRecord record = ErrorRecord.create("1", 1_700_000_000_000L, Diagnostics.CATEGORY_CRASH,
                "crash.uncaught", "中文异常", "main", "stack", Map.of(), "app", "device", "process",
                ErrorRecord.MAX_STACK_BYTES);
        ErrorExport.write(out, List.of(record), new HostInfo("8.0.8", 808, "mobile", "release"),
                "device", 1_700_000_000_000L);
        String text = new String(Files.readAllBytes(out.toPath()), StandardCharsets.UTF_8);
        assertTrue(text.contains("中文异常"));
    }
}
