package com.fongmi.updater;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

public final class Github {

    private static final String REPO = "sunbird89629/TV";

    public record Release(String version, String body, String url, long size, String digest) {
    }

    private Github() {
    }

    public static String getReleases() {
        return "https://api.github.com/repos/" + REPO + "/releases?per_page=100";
    }

    public static Release findUpdate(String releasesJson, String currentVersion, String filename) {
        int[] latest = version(currentVersion);
        if (latest == null) throw new IllegalArgumentException("Invalid app version");
        JsonArray releases = parseReleases(releasesJson);
        Release selected = null;
        for (JsonElement element : releases) {
            if (element == null || !element.isJsonObject()) continue;
            JsonObject release = element.getAsJsonObject();
            if (bool(release, "draft") || bool(release, "prerelease")) continue;
            JsonObject asset = getAsset(release, filename);
            if (asset == null) continue;
            String tag = string(release, "tag_name");
            int[] candidate = version(tag);
            if (candidate == null) continue;
            if (isNewer(candidate, latest)) {
                latest = candidate;
                String name = tag.startsWith("v") ? tag.substring(1) : tag;
                String digest = string(asset, "digest");
                selected = new Release(name, string(release, "body"), string(asset, "browser_download_url"), longValue(asset, "size"), digest);
            }
        }
        return selected;
    }

    // Keep Markdown intact for mobile. The TV dialog still consumes plain text.
    static String getMobileNotes(String body) {
        if (body == null) return "";
        StringBuilder chapter = new StringBuilder();
        boolean found = false;
        for (String line : body.split("\\r?\\n")) {
            String text = line.trim();
            if (!found) {
                if (text.equals("## 更新内容")) found = true;
                else if (text.startsWith("# 手機版 ") || text.startsWith("# 電視版 ")) {
                    return getNotes(body, "mobile");
                }
            } else {
                if (text.startsWith("# ") || text.startsWith("## ")) break;
                chapter.append(line).append('\n');
            }
        }
        return found ? chapter.toString().trim() : body.trim();
    }

    public static String getNotes(String body, String flavor) {
        if (body == null) return "";
        String heading = "leanback".equals(flavor) ? "# 電視版 " : "# 手機版 ";
        StringBuilder notes = new StringBuilder();
        boolean hasSections = false;
        boolean selected = false;
        for (String line : body.split("\\r?\\n")) {
            String text = line.trim();
            if (text.startsWith("# 電視版 ") || text.startsWith("# 手機版 ")) {
                hasSections = true;
                selected = text.startsWith(heading);
            } else if (text.startsWith("# ")) {
                selected = false;
            } else if (selected && !text.isEmpty()) {
                appendNote(notes, text);
            }
        }
        if (hasSections) return notes.toString();
        String changelog = getChangelog(body);
        return changelog.isEmpty() ? body.trim() : changelog;
    }

    private static String getChangelog(String body) {
        StringBuilder notes = new StringBuilder();
        boolean inChangelog = false;
        for (String line : body.split("\\r?\\n")) {
            String text = line.trim();
            if (!inChangelog) {
                if (text.equals("## 更新内容")) inChangelog = true;
                continue;
            }
            if (text.startsWith("# ") || text.startsWith("## ")) break;
            if (!text.isEmpty()) appendNote(notes, text);
        }
        return notes.toString();
    }

    private static void appendNote(StringBuilder notes, String text) {
        text = text.replace("`", "");
        if (notes.length() > 0) notes.append('\n');
        if (text.startsWith("* ") || text.startsWith("- ")) text = "• " + text.substring(2);
        notes.append(text);
    }

    static JsonObject getAsset(JsonObject release, String name) {
        JsonElement assetsElement = release.get("assets");
        if (assetsElement == null || !assetsElement.isJsonArray()) return null;
        JsonArray assets = assetsElement.getAsJsonArray();
        for (JsonElement element : assets) {
            if (element == null || !element.isJsonObject()) continue;
            JsonObject asset = element.getAsJsonObject();
            if (name.equals(string(asset, "name")) && "uploaded".equals(string(asset, "state"))) return asset;
        }
        return null;
    }

    private static JsonArray parseReleases(String json) {
        JsonElement parsed = JsonParser.parseString(json);
        if (parsed == null || !parsed.isJsonArray()) throw new IllegalArgumentException("Invalid releases response");
        return parsed.getAsJsonArray();
    }

    private static boolean isNewer(int[] candidate, int[] current) {
        for (int i = 0; i < current.length; i++) if (candidate[i] != current[i]) return candidate[i] > current[i];
        return false;
    }

    private static int[] version(String tag) {
        if (tag == null) return null;
        String[] parts = (tag.startsWith("v") ? tag.substring(1) : tag).split("\\.", -1);
        if (parts.length != 3) return null;
        int[] version = new int[3];
        try {
            for (int i = 0; i < parts.length; i++) {
                if (!parts[i].matches("[0-9]+")) return null;
                version[i] = Integer.parseInt(parts[i]);
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return version;
    }

    private static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static boolean bool(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsBoolean();
    }

    private static long longValue(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive()) return 0;
        try {
            return value.getAsLong();
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
