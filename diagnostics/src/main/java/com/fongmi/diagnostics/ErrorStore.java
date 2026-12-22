package com.fongmi.diagnostics;

import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Append-only local store for {@link ErrorRecord}s, one JSONL file per day.
 *
 * <p>All methods are synchronized and never throw to callers. Writes are synchronous so a crash
 * handler can persist a record before the process is killed. Capacity is bounded by file count,
 * total bytes and record count; the oldest data is dropped first.</p>
 */
public final class ErrorStore {

    public static final int DEFAULT_MAX_FILES = 7;
    public static final long DEFAULT_MAX_BYTES = 5L * 1024 * 1024;
    public static final int DEFAULT_MAX_RECORDS = 2000;
    public static final long DEFAULT_DEDUPE_WINDOW_MS = 30_000L;

    private static final String PREFIX = "errors-";
    private static final String SUFFIX = ".jsonl";

    public record Stats(int count, long bytes) {
    }

    private final File directory;
    private final LongSupplier clock;
    private final int maxFiles;
    private final long maxBytes;
    private final int maxRecords;
    private final long dedupeWindowMs;
    private final Map<String, Long> dedupe = new HashMap<>();
    private final Map<String, Integer> lineCounts = new HashMap<>();

    public ErrorStore(File directory) {
        this(directory, System::currentTimeMillis, DEFAULT_MAX_FILES, DEFAULT_MAX_BYTES,
                DEFAULT_MAX_RECORDS, DEFAULT_DEDUPE_WINDOW_MS);
    }

    ErrorStore(File directory, LongSupplier clock, int maxFiles, long maxBytes, int maxRecords, long dedupeWindowMs) {
        this.directory = directory;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.maxFiles = Math.max(1, maxFiles);
        this.maxBytes = Math.max(1L, maxBytes);
        this.maxRecords = Math.max(1, maxRecords);
        this.dedupeWindowMs = Math.max(0L, dedupeWindowMs);
    }

    public synchronized boolean append(ErrorRecord record) {
        if (record == null) return false;
        try {
            long now = clock.getAsLong();
            String fingerprint = record.fingerprint();
            Long last = dedupe.get(fingerprint);
            if (last != null && dedupeWindowMs > 0 && now >= last && now - last < dedupeWindowMs) return false;
            if (!ensureDirectory()) return false;
            File file = fileFor(record.time);
            int previousCount = countOf(file);
            String line = record.toJson().toString() + "\n";
            try (Writer writer = new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8)) {
                writer.write(line);
                writer.flush();
            }
            lineCounts.put(file.getName(), previousCount + 1);
            dedupe.put(fingerprint, now);
            pruneDedupe(now);
            prune();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public synchronized List<ErrorRecord> readAll() {
        List<ErrorRecord> records = new ArrayList<>();
        for (File file : dataFiles()) {
            for (String line : readLines(file)) {
                try {
                    ErrorRecord record = ErrorRecord.fromJson(JsonParser.parseString(line).getAsJsonObject());
                    if (record != null) records.add(record);
                } catch (Throwable ignored) {
                    // Ignore a malformed line (for example, a torn write after a crash).
                }
            }
        }
        return records;
    }

    /** Returns up to {@code limit} records, newest first. */
    public synchronized List<ErrorRecord> recent(int limit) {
        if (limit <= 0) return Collections.emptyList();
        List<ErrorRecord> all = readAll();
        int from = Math.max(0, all.size() - limit);
        List<ErrorRecord> result = new ArrayList<>(all.subList(from, all.size()));
        Collections.reverse(result);
        return result;
    }

    public synchronized Stats stats() {
        List<File> files = dataFiles();
        int count = 0;
        long bytes = 0;
        for (File file : files) {
            bytes += file.length();
            count += countOf(file);
        }
        return new Stats(count, bytes);
    }

    public synchronized void clear() {
        for (File file : dataFiles()) {
            delete(file);
        }
        dedupe.clear();
        lineCounts.clear();
    }

    private boolean ensureDirectory() {
        if (directory == null) return false;
        return directory.exists() || directory.mkdirs();
    }

    private File fileFor(long time) {
        String day = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date(time));
        return new File(directory, PREFIX + day + SUFFIX);
    }

    private List<File> dataFiles() {
        List<File> result = new ArrayList<>();
        if (directory == null || !directory.isDirectory()) return result;
        File[] files = directory.listFiles();
        if (files == null) return result;
        for (File file : files) {
            if (file.isFile() && isDataFile(file.getName())) result.add(file);
        }
        result.sort(Comparator.comparing(File::getName));
        return result;
    }

    private static boolean isDataFile(String name) {
        if (name == null || !name.startsWith(PREFIX) || !name.endsWith(SUFFIX)) return false;
        if (name.length() != PREFIX.length() + 8 + SUFFIX.length()) return false;
        for (int i = PREFIX.length(); i < PREFIX.length() + 8; i++) {
            if (!Character.isDigit(name.charAt(i))) return false;
        }
        return true;
    }

    private int countOf(File file) {
        Integer cached = lineCounts.get(file.getName());
        if (cached != null) return cached;
        int count = readLines(file).size();
        lineCounts.put(file.getName(), count);
        return count;
    }

    private void pruneDedupe(long now) {
        if (dedupeWindowMs <= 0) {
            dedupe.clear();
            return;
        }
        Iterator<Map.Entry<String, Long>> iterator = dedupe.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Long> entry = iterator.next();
            Long at = entry.getValue();
            if (at == null || now < at || now - at >= dedupeWindowMs) iterator.remove();
        }
    }

    private void prune() {
        List<File> files = dataFiles();
        while (files.size() > maxFiles) {
            delete(files.remove(0));
        }
        while (files.size() > 1) {
            long totalBytes = 0;
            int totalCount = 0;
            for (File file : files) {
                totalBytes += file.length();
                totalCount += countOf(file);
            }
            if (totalBytes <= maxBytes && totalCount <= maxRecords) return;
            delete(files.remove(0));
        }
        if (files.size() == 1) {
            File file = files.get(0);
            if (file.length() <= maxBytes && countOf(file) <= maxRecords) return;
            trimFile(file);
        }
    }

    private void trimFile(File file) {
        List<String> lines = readLines(file);
        if (lines.isEmpty()) return;
        int keepFrom = lines.size();
        long bytes = 0;
        for (int i = lines.size() - 1; i >= 0; i--) {
            long lineBytes = lines.get(i).getBytes(StandardCharsets.UTF_8).length + 1L;
            int count = lines.size() - i;
            if (count > maxRecords || bytes + lineBytes > maxBytes) break;
            bytes += lineBytes;
            keepFrom = i;
        }
        if (keepFrom >= lines.size()) keepFrom = lines.size() - 1;
        if (keepFrom <= 0) return;
        List<String> kept = new ArrayList<>(lines.subList(keepFrom, lines.size()));
        if (writeLines(file, kept)) lineCounts.put(file.getName(), kept.size());
    }

    private boolean writeLines(File file, List<String> lines) {
        File temp = new File(directory, file.getName() + ".tmp");
        try {
            try (Writer writer = new OutputStreamWriter(new FileOutputStream(temp, false), StandardCharsets.UTF_8)) {
                for (String line : lines) {
                    writer.write(line);
                    writer.write('\n');
                }
                writer.flush();
            }
            if (temp.renameTo(file)) return true;
            try (Writer writer = new OutputStreamWriter(new FileOutputStream(file, false), StandardCharsets.UTF_8)) {
                for (String line : lines) {
                    writer.write(line);
                    writer.write('\n');
                }
                writer.flush();
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (temp.exists()) temp.delete();
        }
    }

    private void delete(File file) {
        try {
            file.delete();
        } catch (Throwable ignored) {
        }
        lineCounts.remove(file.getName());
    }

    private static List<String> readLines(File file) {
        List<String> lines = new ArrayList<>();
        if (file == null || !file.isFile()) return lines;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isEmpty()) lines.add(line);
            }
        } catch (Throwable ignored) {
            // Return whatever was read; a partially unreadable file must not break the UI.
        }
        return lines;
    }
}
