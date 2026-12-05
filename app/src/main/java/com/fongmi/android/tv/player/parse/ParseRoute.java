package com.fongmi.android.tv.player.parse;

import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Parse;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.utils.UrlUtil;
import com.google.common.net.HttpHeaders;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.HashMap;
import java.util.Map;

public final class ParseRoute {

    private ParseRoute() {
    }

    /**
     * Selects the parser exactly like the legacy ParseJob.setParse path: the configured parser is
     * only a starting point, the json:/parse: prefixes override it, and an empty parser falls back
     * to type 0 with the playback URL.
     */
    public static Parse select(Result result, boolean useParse) {
        Parse parse = null;
        if (useParse) parse = VodConfig.get().getParse();
        if (result.getPlayUrl().startsWith("json:")) parse = Parse.get(1, result.getPlayUrl().substring(5));
        if (result.getPlayUrl().startsWith("parse:")) parse = VodConfig.get().getParse(result.getPlayUrl().substring(6));
        if (parse == null || parse.isEmpty()) parse = Parse.get(0, result.getPlayUrl());
        return parse;
    }

    /**
     * Configured headers win only when they are not empty, otherwise the result headers are used.
     */
    public static Map<String, String> resolveHeaders(Parse parse, Result result) {
        Map<String, String> configured = parse.getHeader();
        return new HashMap<>(configured.isEmpty() ? result.getHeader() : configured);
    }

    /**
     * Extracts the playback headers returned next to the JSON URL. Only UA/Referer/Cookie are
     * accepted, matching the legacy case-insensitive lookup, and the fallback is used when the
     * response carries none of them.
     */
    static Map<String, String> metadata(JsonObject object, Map<String, String> fallback) {
        Map<String, String> headers = new HashMap<>();
        for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
            String name = entry.getKey();
            if (!entry.getValue().isJsonNull() && (name.equalsIgnoreCase(HttpHeaders.USER_AGENT) || name.equalsIgnoreCase(HttpHeaders.REFERER) || name.equalsIgnoreCase(HttpHeaders.COOKIE) || name.equalsIgnoreCase("ua"))) headers.put(UrlUtil.fixHeader(name), entry.getValue().getAsString());
        }
        return headers.isEmpty() ? fallback : headers;
    }
}
