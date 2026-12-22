package com.fongmi.diagnostics;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Entry point for local exception/event collection.
 *
 * <p>Records are persisted under {@code filesDir/diagnostics} and only leave the device when the
 * user explicitly exports them from the settings screen. This module has no network code.</p>
 */
public final class Diagnostics {

    public static final String CATEGORY_CRASH = "crash";
    public static final String CATEGORY_PLAYER = "player";
    public static final String CATEGORY_OFFLINE = "offline";
    public static final String CATEGORY_SPIDER = "spider";

    private static final String PREFS_NAME = "diagnostics";
    private static final String KEY_EXIT_SCANNED_AT = "exit_scanned_at";
    private static final String KEY_LAST_JAVA_CRASH_AT = "last_java_crash_at";
    private static final long CRASH_EXIT_DEDUPE_MS = 5_000L;
    private static final int MAX_EXIT_TRACE_BYTES = ErrorRecord.MAX_TRACE_BYTES;
    private static final Object LOCK = new Object();
    private static final AtomicLong SEQUENCE = new AtomicLong();

    private static volatile Context appContext;
    private static volatile SharedPreferences prefs;
    private static volatile ErrorConfig config;
    private static volatile ErrorStore store;
    private static volatile HostInfo host = HostInfo.UNKNOWN;
    private static volatile String device = "";
    private static volatile String processName = "";
    private static boolean handlerInstalled;
    private static boolean exitCollectorStarted;

    private Diagnostics() {
    }

    /**
     * Initializes the store and, in the main process, installs the uncaught exception handler and
     * schedules collection of previous process exit reasons. Safe to call in every process.
     */
    public static void install(Context context, HostInfo info) {
        if (context == null) return;
        boolean main;
        synchronized (LOCK) {
            if (appContext == null) {
                Context application = context.getApplicationContext();
                appContext = application != null ? application : context;
                prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                config = new ErrorConfig(new ErrorConfig.Backend() {
                    @Override
                    public boolean getBoolean(String key, boolean defaultValue) {
                        try {
                            return prefs.getBoolean(key, defaultValue);
                        } catch (Throwable ignored) {
                            return defaultValue;
                        }
                    }

                    @Override
                    public void putBoolean(String key, boolean value) {
                        try {
                            prefs.edit().putBoolean(key, value).apply();
                        } catch (Throwable ignored) {
                        }
                    }
                });
                store = new ErrorStore(new File(appContext.getFilesDir(), "diagnostics"));
                device = buildDeviceSummary();
                processName = ProcessUtil.currentProcessName(appContext);
            }
            if (info != null) host = info;
            main = ProcessUtil.isMainProcess(appContext);
        }
        if (!main) return;
        installUncaughtHandler();
        startExitInfoCollector();
    }

    public static void record(String category, String event, String message,
                              @Nullable Throwable error, @Nullable Map<String, String> details) {
        try {
            ErrorConfig currentConfig = config;
            if (currentConfig == null || !currentConfig.isRecordingEnabled(category)) return;
            long now = System.currentTimeMillis();
            String text = message;
            if ((text == null || text.isEmpty()) && error != null) text = ErrorRecord.messageOf(error);
            if (text == null) text = "";
            String stack = error == null ? "" : ErrorRecord.formatThrowable(error);
            writeRecord(category, event, text, Thread.currentThread().getName(), stack, details,
                    ErrorRecord.MAX_STACK_BYTES, now);
        } catch (Throwable ignored) {
            // Logging must never affect the caller.
        }
    }

    public static boolean isMasterEnabled() {
        ErrorConfig current = config;
        return current == null || current.isMasterEnabled();
    }

    public static void setMasterEnabled(boolean enabled) {
        ErrorConfig current = config;
        if (current == null) return;
        try {
            current.setMasterEnabled(enabled);
        } catch (Throwable ignored) {
        }
    }

    public static boolean isCategoryEnabled(String category) {
        ErrorConfig current = config;
        return current == null || current.isCategoryEnabled(category);
    }

    public static void setCategoryEnabled(String category, boolean enabled) {
        ErrorConfig current = config;
        if (current == null) return;
        try {
            current.setCategoryEnabled(category, enabled);
        } catch (Throwable ignored) {
        }
    }

    public static List<ErrorRecord> recent(int limit) {
        ErrorStore current = store;
        if (current == null) return Collections.emptyList();
        try {
            return current.recent(limit);
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    @Nullable
    public static ErrorRecord find(String id) {
        ErrorStore current = store;
        if (current == null || id == null || id.isEmpty()) return null;
        try {
            for (ErrorRecord record : current.readAll()) {
                if (record != null && id.equals(record.id)) return record;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static ErrorStore.Stats stats() {
        ErrorStore current = store;
        if (current == null) return new ErrorStore.Stats(0, 0L);
        try {
            return current.stats();
        } catch (Throwable ignored) {
            return new ErrorStore.Stats(0, 0L);
        }
    }

    public static void clear() {
        ErrorStore current = store;
        if (current == null) return;
        try {
            current.clear();
        } catch (Throwable ignored) {
        }
    }

    public static boolean writeExport(File out) {
        try {
            ErrorStore current = store;
            if (current == null || out == null) return false;
            List<ErrorRecord> records = current.readAll();
            if (records.isEmpty()) return false;
            ErrorExport.write(out, records, host == null ? HostInfo.UNKNOWN : host, device, System.currentTimeMillis());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Reads previous process exit reasons (ANR / native crash / uncaught crash) on API 30+. */
    public static void collectPreviousExitInfo() {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
            Context context = appContext;
            ErrorConfig currentConfig = config;
            if (context == null || !ProcessUtil.isMainProcess(context)) return;
            ExitInfoCollector.collect(context, currentConfig);
        } catch (Throwable ignored) {
        }
    }

    private static void startExitInfoCollector() {
        synchronized (LOCK) {
            if (exitCollectorStarted) return;
            exitCollectorStarted = true;
        }
        try {
            Thread thread = new Thread(Diagnostics::collectPreviousExitInfo, "diagnostics-exit-info");
            thread.setDaemon(true);
            thread.start();
        } catch (Throwable ignored) {
        }
    }

    private static void installUncaughtHandler() {
        synchronized (LOCK) {
            if (handlerInstalled) return;
            handlerInstalled = true;
        }
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.UncaughtExceptionHandler handler = new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable error) {
                try {
                    long now = System.currentTimeMillis();
                    String name = thread == null ? "" : thread.getName();
                    String message = ErrorRecord.messageOf(error);
                    String stack = ErrorRecord.formatThrowable(error);
                    boolean written = writeRecord(CATEGORY_CRASH, "crash.uncaught", message, name, stack,
                            null, ErrorRecord.MAX_STACK_BYTES, now);
                    if (written) markJavaCrash(now);
                } catch (Throwable ignored) {
                } finally {
                    try {
                        if (previous != null) previous.uncaughtException(thread, error);
                        else {
                            Log.e("Diagnostics", "Uncaught exception in " + thread, error);
                            Process.killProcess(Process.myPid());
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        };
        Thread.setDefaultUncaughtExceptionHandler(handler);
    }

    private static boolean writeRecord(String category, String event, String message, String threadName,
                                       String stack, @Nullable Map<String, String> details,
                                       int maxStackBytes, long time) {
        try {
            ErrorConfig currentConfig = config;
            ErrorStore currentStore = store;
            if (currentConfig == null || currentStore == null) return false;
            if (!currentConfig.isRecordingEnabled(category)) return false;
            HostInfo currentHost = host == null ? HostInfo.UNKNOWN : host;
            ErrorRecord record = ErrorRecord.create(
                    nextId(time), time, category, event, message, threadName, stack, details,
                    currentHost.summary(), device, processName, maxStackBytes);
            return currentStore.append(record);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String nextId(long time) {
        return time + "-" + SEQUENCE.incrementAndGet();
    }

    private static void markJavaCrash(long time) {
        try {
            SharedPreferences current = prefs;
            if (current != null) current.edit().putLong(KEY_LAST_JAVA_CRASH_AT, time).commit();
        } catch (Throwable ignored) {
        }
    }

    private static long prefLong(String key, long defaultValue) {
        try {
            SharedPreferences current = prefs;
            return current == null ? defaultValue : current.getLong(key, defaultValue);
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    private static void putPrefLong(String key, long value) {
        try {
            SharedPreferences current = prefs;
            if (current != null) current.edit().putLong(key, value).apply();
        } catch (Throwable ignored) {
        }
    }

    private static String buildDeviceSummary() {
        try {
            String manufacturer = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER;
            String model = Build.MODEL == null ? "" : Build.MODEL;
            String name = (manufacturer + " " + model).trim();
            return name + " (Android " + Build.VERSION.RELEASE + ", API " + Build.VERSION.SDK_INT + ")";
        } catch (Throwable ignored) {
            return "";
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private static final class ExitInfoCollector {

        private ExitInfoCollector() {
        }

        static void collect(Context context, @Nullable ErrorConfig currentConfig) {
            try {
                ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                if (manager == null) return;
                List<ApplicationExitInfo> exits = manager.getHistoricalProcessExitReasons(context.getPackageName(), 0, 10);
                if (exits == null || exits.isEmpty()) return;
                long lastScanned = prefLong(KEY_EXIT_SCANNED_AT, 0L);
                long lastJavaCrash = prefLong(KEY_LAST_JAVA_CRASH_AT, 0L);
                String mainProcess = context.getPackageName();
                List<ApplicationExitInfo> ordered = new ArrayList<>(exits);
                ordered.sort(Comparator.comparingLong(ApplicationExitInfo::getTimestamp));
                long newest = lastScanned;
                for (ApplicationExitInfo info : ordered) {
                    if (info == null) continue;
                    long timestamp = info.getTimestamp();
                    if (timestamp <= lastScanned) continue;
                    if (!mainProcess.equals(info.getProcessName())) continue;
                    if (timestamp > newest) newest = timestamp;
                    if (currentConfig == null || !currentConfig.isRecordingEnabled(CATEGORY_CRASH)) continue;
                    int reason = info.getReason();
                    String event;
                    String message;
                    String stack;
                    if (reason == ApplicationExitInfo.REASON_ANR) {
                        event = "crash.anr";
                        message = nonEmpty(info.getDescription(), "Application not responding");
                        stack = readTrace(info, MAX_EXIT_TRACE_BYTES);
                    } else if (reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                        event = "crash.native";
                        message = nonEmpty(info.getDescription(), "Native crash");
                        stack = readTrace(info, MAX_EXIT_TRACE_BYTES);
                    } else if (reason == ApplicationExitInfo.REASON_CRASH) {
                        if (lastJavaCrash > 0 && Math.abs(timestamp - lastJavaCrash) <= CRASH_EXIT_DEDUPE_MS) continue;
                        event = "crash.exit";
                        message = nonEmpty(info.getDescription(), "Process crashed");
                        stack = readTrace(info, MAX_EXIT_TRACE_BYTES);
                    } else {
                        continue;
                    }
                    Map<String, String> details = new LinkedHashMap<>();
                    details.put("reasonCode", String.valueOf(reason));
                    details.put("timestamp", String.valueOf(timestamp));
                    details.put("importance", String.valueOf(info.getImportance()));
                    String description = info.getDescription();
                    if (description != null && !description.isEmpty()) details.put("description", description);
                    writeRecord(CATEGORY_CRASH, event, message, "system", stack, details,
                            ErrorRecord.MAX_TRACE_BYTES, timestamp);
                }
                if (newest > lastScanned) putPrefLong(KEY_EXIT_SCANNED_AT, newest);
            } catch (Throwable ignored) {
            }
        }

        private static String nonEmpty(String value, String fallback) {
            return value == null || value.trim().isEmpty() ? fallback : value;
        }

        private static String readTrace(ApplicationExitInfo info, int maxBytes) {
            try (InputStream input = info.getTraceInputStream()) {
                if (input == null) return "";
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    int remaining = maxBytes - output.size();
                    if (remaining <= 0) break;
                    output.write(buffer, 0, Math.min(read, remaining));
                    if (output.size() >= maxBytes) break;
                }
                return new String(output.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            } catch (Throwable ignored) {
                return "";
            }
        }
    }
}
