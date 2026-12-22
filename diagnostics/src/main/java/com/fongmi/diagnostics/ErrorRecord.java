package com.fongmi.diagnostics;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** One persisted exception/event record. JSON is built manually so R8 needs no reflection keep rules. */
public final class ErrorRecord {

    public static final int MAX_MESSAGE_BYTES = 2 * 1024;
    public static final int MAX_STACK_BYTES = 32 * 1024;
    public static final int MAX_TRACE_BYTES = 64 * 1024;
    public static final int MAX_DETAILS_BYTES = 4 * 1024;
    static final int MAX_DETAIL_VALUE_BYTES = 1024;
    static final int MAX_DETAIL_KEY_BYTES = 128;
    static final int MAX_THREAD_BYTES = 256;
    static final String TRUNCATED = "\n...[truncated]";

    public final String id;
    public final long time;
    public final String category;
    public final String event;
    public final String message;
    public final String thread;
    public final String stack;
    public final Map<String, String> details;
    public final String app;
    public final String device;
    public final String process;

    ErrorRecord(String id, long time, String category, String event, String message,
                String thread, String stack, Map<String, String> details,
                String app, String device, String process) {
        this.id = id == null ? "" : id;
        this.time = time;
        this.category = category == null ? "" : category;
        this.event = event == null ? "" : event;
        this.message = message == null ? "" : message;
        this.thread = thread == null ? "" : thread;
        this.stack = stack == null ? "" : stack;
        this.details = details == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(details));
        this.app = app == null ? "" : app;
        this.device = device == null ? "" : device;
        this.process = process == null ? "" : process;
    }

    static ErrorRecord create(String id, long time, String category, String event, String message,
                              String thread, String stack, Map<String, String> details,
                              String app, String device, String process, int maxStackBytes) {
        return new ErrorRecord(
                id,
                time,
                category,
                event,
                truncate(message, MAX_MESSAGE_BYTES),
                truncate(thread, MAX_THREAD_BYTES),
                truncate(stack, maxStackBytes),
                limitDetails(details),
                app,
                device,
                process
        );
    }

    static String formatThrowable(Throwable error) {
        if (error == null) return "";
        try {
            StringWriter out = new StringWriter();
            PrintWriter writer = new PrintWriter(out);
            error.printStackTrace(writer);
            writer.flush();
            return out.toString();
        } catch (Throwable ignored) {
            return error.toString();
        }
    }

    static String messageOf(Throwable error) {
        if (error == null) return "";
        String name = error.getClass().getSimpleName();
        if (name.isEmpty()) name = error.getClass().getName();
        String message = error.getMessage();
        return message == null || message.trim().isEmpty() ? name : name + ": " + message;
    }

    String fingerprint() {
        String top = "";
        if (!stack.isEmpty()) {
            for (String line : stack.split("\\R")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    top = trimmed;
                    break;
                }
            }
        }
        return category + "|" + event + "|" + message + "|" + top;
    }

    public JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("v", 1);
        json.addProperty("id", id);
        json.addProperty("time", time);
        json.addProperty("category", category);
        json.addProperty("event", event);
        json.addProperty("message", message);
        json.addProperty("thread", thread);
        json.addProperty("stack", stack);
        json.addProperty("app", app);
        json.addProperty("device", device);
        json.addProperty("process", process);
        JsonObject map = new JsonObject();
        for (Map.Entry<String, String> entry : details.entrySet()) {
            map.addProperty(entry.getKey(), entry.getValue());
        }
        json.add("details", map);
        return json;
    }

    static ErrorRecord fromJson(JsonObject json) {
        if (json == null) return null;
        Map<String, String> map = new LinkedHashMap<>();
        JsonElement details = json.get("details");
        if (details != null && details.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : details.getAsJsonObject().entrySet()) {
                JsonElement value = entry.getValue();
                if (value == null || value.isJsonNull()) continue;
                map.put(entry.getKey(), value.isJsonPrimitive() ? value.getAsString() : value.toString());
            }
        }
        return new ErrorRecord(
                string(json, "id"),
                number(json, "time"),
                string(json, "category"),
                string(json, "event"),
                string(json, "message"),
                string(json, "thread"),
                string(json, "stack"),
                map,
                string(json, "app"),
                string(json, "device"),
                string(json, "process")
        );
    }

    private static String string(JsonObject json, String key) {
        JsonElement element = json.get(key);
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive()) return "";
        try {
            return element.getAsString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static long number(JsonObject json, String key) {
        JsonElement element = json.get(key);
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive()) return 0L;
        try {
            return element.getAsLong();
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    public String toText() {
        StringBuilder out = new StringBuilder();
        out.append('[').append(formatTime(time)).append("] [").append(category).append("] ").append(event).append('\n');
        if (!message.isEmpty()) out.append("message: ").append(message).append('\n');
        if (!thread.isEmpty()) out.append("thread: ").append(thread).append('\n');
        if (!app.isEmpty()) out.append("app: ").append(app).append('\n');
        if (!device.isEmpty()) out.append("device: ").append(device).append('\n');
        if (!process.isEmpty()) out.append("process: ").append(process).append('\n');
        if (!details.isEmpty()) {
            out.append("details:\n");
            for (Map.Entry<String, String> entry : details.entrySet()) {
                out.append("  ").append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
            }
        }
        if (!stack.isEmpty()) {
            out.append("stack:\n").append(stack);
            if (!stack.endsWith("\n")) out.append('\n');
        }
        out.append('\n');
        return out.toString();
    }

    static String formatTime(long time) {
        try {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date(time));
        } catch (Throwable ignored) {
            return String.valueOf(time);
        }
    }

    private static Map<String, String> limitDetails(Map<String, String> source) {
        if (source == null || source.isEmpty()) return Collections.emptyMap();
        Map<String, String> result = new LinkedHashMap<>();
        int used = 0;
        for (Map.Entry<String, String> entry : source.entrySet()) {
            if (entry.getKey() == null) continue;
            String key = truncate(entry.getKey(), MAX_DETAIL_KEY_BYTES);
            String value = truncate(entry.getValue(), MAX_DETAIL_VALUE_BYTES);
            int cost = utf8Length(key) + utf8Length(value) + 4;
            if (used + cost > MAX_DETAILS_BYTES) break;
            result.put(key, value);
            used += cost;
        }
        return result;
    }

    static String truncate(String value, int maxBytes) {
        if (value == null || value.isEmpty()) return "";
        if (maxBytes <= 0) return "";
        if (utf8Length(value) <= maxBytes) return value;
        int markerBytes = TRUNCATED.getBytes(StandardCharsets.UTF_8).length;
        if (maxBytes <= markerBytes) return TRUNCATED.substring(0, Math.min(TRUNCATED.length(), maxBytes));
        int budget = maxBytes - markerBytes;
        StringBuilder out = new StringBuilder();
        int used = 0;
        for (int i = 0; i < value.length(); ) {
            int codePoint = value.codePointAt(i);
            int bytes = utf8Bytes(codePoint);
            if (used + bytes > budget) break;
            out.appendCodePoint(codePoint);
            used += bytes;
            i += Character.charCount(codePoint);
        }
        out.append(TRUNCATED);
        return out.toString();
    }

    private static int utf8Length(String value) {
        int bytes = 0;
        for (int i = 0; i < value.length(); ) {
            int codePoint = value.codePointAt(i);
            bytes += utf8Bytes(codePoint);
            i += Character.charCount(codePoint);
        }
        return bytes;
    }

    private static int utf8Bytes(int codePoint) {
        if (codePoint <= 0x7F) return 1;
        if (codePoint <= 0x7FF) return 2;
        if (codePoint <= 0xFFFF) return 3;
        return 4;
    }
}
