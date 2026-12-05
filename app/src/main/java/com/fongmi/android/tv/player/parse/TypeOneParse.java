package com.fongmi.android.tv.player.parse;

import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.bean.Parse;
import com.fongmi.android.tv.bean.Result;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Json;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Type 1 (JSON API) parser used by the mobile playback path. It only resolves the playback URL and
 * headers; it never starts a player or a WebView.
 */
public final class TypeOneParse {

    private TypeOneParse() {
    }

    public record Resolved(String url, Map<String, String> headers) {
    }

    /**
     * Resolves a type 1 parser synchronously with a bounded deadline. The underlying OkHttp call is
     * always cancelled before this method returns or throws, and waiting can be interrupted so the
     * caller can abandon the parse. Non 2xx, malformed or empty responses are reported as
     * {@link IOException}; nothing from the URL, headers or exception is logged here.
     *
     * @return the resolved URL and headers, or null when the parser is not a type 1 parser
     */
    public static Resolved resolve(Parse parser, Result result) throws IOException, InterruptedException {
        if (parser == null || parser.getType() != 1) return null;
        String webUrl = result == null ? "" : result.getUrl().v();
        String url = requestUrl(parser, webUrl);
        if (url.isEmpty()) throw new IOException("Empty parse request");
        Map<String, String> headers = requestHeaders(parser, result);
        Call call;
        try {
            call = newCall(parser, webUrl, headers);
        } catch (RuntimeException e) {
            throw new IOException("Invalid parse request");
        }
        CompletableFuture<Response> future = new CompletableFuture<>();
        Response response = null;
        try {
            call.enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                    future.completeExceptionally(e);
                }

                @Override
                public void onResponse(Call call, Response value) {
                    if (!future.complete(value)) value.close();
                }
            });
            try {
                response = future.get(Constant.TIMEOUT_PARSE_DEF, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                discard(future, call);
                throw new IOException("Parse request timed out");
            } catch (InterruptedException e) {
                discard(future, call);
                throw e;
            } catch (ExecutionException e) {
                discard(future, call);
                Throwable cause = e.getCause();
                if (cause instanceof IOException error) throw error;
                throw new IOException("Parse request failed");
            }
            if (!response.isSuccessful()) throw new IOException("Parse request failed");
            ResponseBody body = response.body();
            if (body == null) throw new IOException("Empty parse response");
            Resolved resolved = readJson(body.string(), headers);
            if (resolved == null) throw new IOException("Empty parse result");
            return resolved;
        } finally {
            if (response != null) response.close();
            call.cancel();
        }
    }

    static String requestUrl(Parse parser, String webUrl) {
        return parser.getUrl() + webUrl;
    }

    static Call newCall(Parse parser, String webUrl, Map<String, String> headers) {
        return OkHttp.newCall(requestUrl(parser, webUrl), headers);
    }

    /**
     * Mobile requests must not carry a Range header; a copied map is returned so the configured or
     * result headers stay untouched.
     */
    static Map<String, String> requestHeaders(Parse parser, Result result) {
        Map<String, String> headers = result == null ? new HashMap<>(parser.getHeader()) : ParseRoute.resolveHeaders(parser, result);
        headers.keySet().removeIf("Range"::equalsIgnoreCase);
        return headers;
    }

    /**
     * Shared with ParseJob so the web JSON parser and the aggregate type 1 branch keep the legacy
     * top-level url / data.url lookup and header fallback.
     *
     * @return the resolved URL and headers, or null when the response has no playback URL
     */
    static Resolved readJson(String body, Map<String, String> fallback) throws IOException {
        if (body == null || body.trim().isEmpty()) throw new IOException("Empty parse response");
        try {
            JsonElement element = Json.parse(body);
            if (element == null || !element.isJsonObject()) throw new IOException("Malformed parse response");
            JsonObject object = element.getAsJsonObject();
            String url = Json.safeString(object, "url");
            if (url.isEmpty()) {
                JsonObject data = object.getAsJsonObject("data");
                if (data != null) url = Json.safeString(data, "url");
            }
            if (url.isEmpty()) return null;
            return new Resolved(url, ParseRoute.metadata(object, fallback));
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("Malformed parse response");
        }
    }

    private static void discard(CompletableFuture<Response> future, Call call) {
        call.cancel();
        future.whenComplete((response, error) -> {
            if (response != null) response.close();
        });
        future.cancel(true);
    }
}
