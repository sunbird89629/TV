package com.fongmi.android.tv.offline;

import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.exoplayer.offline.DownloadRequest;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Application data stored in {@link DownloadRequest#data}.
 *
 * <p>The media3 download index persists this byte array. It contains the title used by the
 * offline list and the per-request HTTP headers. Headers are never written to logs. The payload
 * is deliberately JSON with stable field names so that it remains readable across app restarts.
 * </p>
 */
final class OfflineRequestData {

    private static final Set<String> BLOCKED_HEADERS = Set.of(
            "host", "content-length", "connection", "transfer-encoding", "range", "if-range"
    );
    private static final Payload EMPTY = emptyPayload();

    private OfflineRequestData() {
    }

    static byte[] encode(@Nullable String title, @Nullable Map<String, String> headers) {
        JsonObject root = new JsonObject();
        root.addProperty("v", 1);
        root.addProperty("title", title == null ? "" : title);
        JsonObject values = new JsonObject();
        for (Map.Entry<String, String> entry : sanitize(headers).entrySet()) {
            values.addProperty(entry.getKey(), entry.getValue());
        }
        root.add("headers", values);
        return root.toString().getBytes(StandardCharsets.UTF_8);
    }

    static String title(@Nullable DownloadRequest request) {
        if (request == null) return "";
        Payload payload = decode(request.data);
        if (payload.title != null && !payload.title.trim().isEmpty()) return payload.title;
        return fallbackTitle(request.uri, request.id);
    }

    static Map<String, String> headers(@Nullable DownloadRequest request) {
        if (request == null) return Collections.emptyMap();
        Map<String, String> headers = decode(request.data).headers;
        return headers == null ? Collections.emptyMap() : headers;
    }

    static Map<String, String> sanitize(@Nullable Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) return Collections.emptyMap();
        LinkedHashMap<String, String> safe = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String name = entry.getKey() == null ? null : entry.getKey().trim();
            String value = entry.getValue() == null ? null : entry.getValue().trim();
            if (name == null || value == null || name.isEmpty() || value.isEmpty()) continue;
            if (!isHeaderName(name)) continue;
            if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) continue;
            if (BLOCKED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) continue;
            safe.put(name, value);
        }
        return safe.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(safe);
    }

    static Payload decode(@Nullable byte[] data) {
        if (data == null || data.length == 0) return EMPTY;
        try {
            JsonElement parsed = JsonParser.parseString(new String(data, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) return EMPTY;
            JsonObject root = parsed.getAsJsonObject();
            Payload payload = new Payload();
            payload.version = root.has("v") ? root.get("v").getAsInt() : 1;
            payload.title = root.has("title") && root.get("title").isJsonPrimitive()
                    ? root.get("title").getAsString() : "";
            LinkedHashMap<String, String> headers = new LinkedHashMap<>();
            if (root.has("headers") && root.get("headers").isJsonObject()) {
                for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject("headers").entrySet()) {
                    JsonElement value = entry.getValue();
                    if (value != null && value.isJsonPrimitive()) headers.put(entry.getKey(), value.getAsString());
                }
            }
            payload.headers = new LinkedHashMap<>(sanitize(headers));
            return payload;
        } catch (RuntimeException ignored) {
            // The application data is optional. A malformed value must not break playback or the
            // download list, so fall back to an empty payload.
            return EMPTY;
        }
    }

    private static boolean isHeaderName(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean alphaNumeric = c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
            if (alphaNumeric) continue;
            switch (c) {
                case '!':
                case '#':
                case '$':
                case '%':
                case '&':
                case '\'':
                case '*':
                case '+':
                case '-':
                case '.':
                case '^':
                case '_':
                case '`':
                case '|':
                case '~':
                    continue;
                default:
                    return false;
            }
        }
        return true;
    }

    private static String fallbackTitle(@Nullable Uri uri, @Nullable String id) {
        if (uri != null) {
            String last = uri.getLastPathSegment();
            if (last != null && !last.trim().isEmpty()) return last;
        }
        return id == null ? "" : id;
    }

    private static Payload emptyPayload() {
        Payload payload = new Payload();
        payload.version = 1;
        payload.title = "";
        payload.headers = Collections.emptyMap();
        return payload;
    }

    static final class Payload {
        int version;
        String title;
        Map<String, String> headers;
    }
}
