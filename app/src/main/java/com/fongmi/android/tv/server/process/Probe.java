package com.fongmi.android.tv.server.process;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.player.StreamHarvest;
import com.fongmi.android.tv.server.Nano;
import com.fongmi.android.tv.server.impl.Process;
import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.utils.Decoder;
import com.github.catvod.utils.Json;
import com.google.gson.JsonObject;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.List;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Method;
import fi.iki.elonen.NanoHTTPD.Response;
import fi.iki.elonen.NanoHTTPD.Response.Status;
import okhttp3.HttpUrl;

/**
 * 订阅调试台的只读后端。
 *
 * <p>这里只回答三个问题：这个订阅里有什么站点、某个 CMS 站现在能不能用、当前 App 的配置指纹是什么。
 *
 * <p>硬性约束：不写数据库、不调用 {@link VodConfig#load}、不碰 {@link LiveConfig}、
 * 不注册 OkHttp 的拦截器 / DNS / 代理。所有解析都走生产同一个解析器（{@link Site#objectFrom}、
 * {@link SiteApi}），保证「测出来的」和「真跑起来的」是同一套逻辑，但不产生任何副作用。
 *
 * <p>爬虫站（type 3）不在这里测 —— 那要走 {@code /spider-api}，它有独立的会话与隔离的加载器。
 */
public final class Probe implements Process {

    private static final String API = "/probe-api";

    @Override
    public boolean isRequest(IHTTPSession session, String url) {
        return url.equals(API) || url.startsWith(API + "/");
    }

    @Override
    public Response doResponse(IHTTPSession session, String url, Map<String, String> files) {
        try {
            requireOrigin(session.getHeaders());
            if (session.getMethod() != Method.POST) return error(Status.METHOD_NOT_ALLOWED, "POST required");
            String type = session.getHeaders().get("content-type");
            if (type == null || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) return error(Status.UNSUPPORTED_MEDIA_TYPE, "application/json required");
            JSONObject body = body(files);
            return switch (url.substring(API.length())) {
                case "/sites" -> json(sites(body));
                case "/cms" -> json(cms(body));
                case "/state" -> json(state());
                case "/harvest" -> json(harvest());
                default -> error(Status.NOT_FOUND, "Unknown probe request");
            };
        } catch (IllegalArgumentException error) {
            return error(Status.BAD_REQUEST, error.getMessage());
        } catch (Exception error) {
            return error(Status.INTERNAL_ERROR, error.getMessage() == null ? error.toString() : error.getMessage());
        }
    }

    /** 解析一个订阅（URL 或直接给的 JSON），列出站点。只读：不保存、不切换。 */
    private JSONObject sites(JSONObject body) throws Exception {
        String text = TextUtils.isEmpty(body.optString("json")) ? fetch(required(body, "url")) : body.optString("json");
        JsonObject object = Json.parse(text).getAsJsonObject();
        if (object.has("msg")) throw new IllegalArgumentException(object.get("msg").getAsString());
        if (object.has("urls")) throw new IllegalArgumentException("这是多仓配置（urls），不是单个订阅。请填一个具体的订阅地址。");
        String spider = Json.safeString(object, "spider");
        List<Site> sites = Json.safeListElement(object, "sites").stream().map(element -> Site.objectFrom(element, spider)).toList();
        JSONArray array = new JSONArray();
        for (Site site : sites) array.put(site(site));
        JSONObject config = new JSONObject().put("name", Json.safeString(object, "name")).put("count", sites.size());
        return new JSONObject().put("config", config).put("sites", array).put("spider", spider == null ? "" : spider);
    }

    /** CMS 站（非 type 3）的可用性：首页 + 可选搜索。走生产同一个 {@link SiteApi}。 */
    private JSONObject cms(JSONObject body) throws Exception {
        // org.json.JSONObject 不是 POJO，Gson 会把它当内部字段序列化；必须先转成 JSON 文本再解析
        Site site = Site.objectFrom(Json.parse(body.getJSONObject("site").toString()), "");
        if (site.getKey().isEmpty()) throw new IllegalArgumentException("站点缺少 key");
        if (site.getType() == 3) throw new IllegalArgumentException("爬虫站请走 /spider-api，这里只测 CMS 站");
        JSONObject result = new JSONObject();
        long start = System.currentTimeMillis();
        try {
            Result home = SiteApi.homeContent(site);
            result.put("home", new JSONObject().put("ms", System.currentTimeMillis() - start).put("class", home.getTypes().size()).put("list", home.getList().size()).put("data", App.gson().toJson(home)));
        } catch (Exception error) {
            result.put("home", new JSONObject().put("ms", System.currentTimeMillis() - start).put("error", message(error)));
        }
        String keyword = body.optString("keyword");
        if (!TextUtils.isEmpty(keyword)) {
            start = System.currentTimeMillis();
            try {
                Result search = SiteApi.searchContent(site, keyword, false, "1");
                result.put("search", new JSONObject().put("ms", System.currentTimeMillis() - start).put("count", search.getList().size()).put("data", App.gson().toJson(search)));
            } catch (Exception error) {
                result.put("search", new JSONObject().put("ms", System.currentTimeMillis() - start).put("error", message(error)));
            }
        }
        return result;
    }

    /** 最近一次从 webview:// 播放通道里采集到的真实媒体地址。 */
    private JSONObject harvest() throws Exception {
        StreamHarvest.Entry entry = StreamHarvest.get();
        if (entry == null) return new JSONObject().put("found", false);
        return new JSONObject()
                .put("found", true)
                .put("url", entry.url())
                .put("headers", new JSONObject(entry.headers()))
                .put("ageMs", System.currentTimeMillis() - entry.at())
                .put("durationMs", entry.durationMs())
                .put("source", entry.source())
                .put("expired", entry.isExpired());
    }

    /** 副作用基线：跑前跑后各取一次，用来证明没动过东西。 */
    private JSONObject state() throws Exception {
        return new JSONObject()
                .put("configUrl", text(VodConfig.getUrl()))
                .put("configCount", Config.getAll(VodConfig.VOD).size())
                .put("siteCount", VodConfig.get().getSites().size())
                .put("home", VodConfig.get().getHome().getKey())
                .put("liveUrl", text(LiveConfig.get().getConfig().getUrl()));
    }

    private JSONObject site(Site site) throws Exception {
        return new JSONObject()
                .put("key", site.getKey())
                .put("name", site.getName())
                .put("type", site.getType())
                .put("api", site.getApi())
                .put("ext", site.getExt())
                .put("jar", site.getJar())
                .put("searchable", site.getSearchable())
                .put("quickSearch", site.getQuickSearch());
    }

    private static String fetch(String url) throws Exception {
        return Decoder.getJson(UrlUtil.convert(url), "Probe");
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static String message(Exception error) {
        String message = error.getMessage();
        return TextUtils.isEmpty(message) ? error.toString() : message;
    }

    private static String required(JSONObject body, String name) {
        String value = body.optString(name);
        if (TextUtils.isEmpty(value)) throw new IllegalArgumentException("缺少参数：" + name);
        return value.trim();
    }

    private static JSONObject body(Map<String, String> files) throws Exception {
        String text = files == null ? null : files.get("postData");
        if (TextUtils.isEmpty(text)) return new JSONObject();
        if (text.length() > 4 * 1024 * 1024) throw new IllegalArgumentException("请求体过大");
        JSONTokener parser = new JSONTokener(text);
        Object value = parser.nextValue();
        if (!(value instanceof JSONObject object) || parser.nextClean() != 0) throw new IllegalArgumentException("请求体必须是 JSON 对象");
        return object;
    }

    private static void requireOrigin(Map<String, String> headers) {
        if ("cross-site".equals(headers.get("sec-fetch-site"))) throw new IllegalArgumentException("Same origin required");
        String origin = headers.get("origin");
        if (origin == null) return;
        HttpUrl source = HttpUrl.parse(origin);
        String host = headers.get("host");
        HttpUrl target = host == null ? null : HttpUrl.parse("http://" + host);
        if (source == null || target == null || !source.equals(target)) throw new IllegalArgumentException("Same origin required");
    }

    private static Response json(JSONObject body) {
        Response response = NanoHTTPD.newFixedLengthResponse(Status.OK, "application/json; charset=utf-8", body.toString());
        response.addHeader("Cache-Control", "no-store");
        return response;
    }

    private static Response error(Status status, String message) {
        try {
            Response response = NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=utf-8", new JSONObject().put("error", message == null ? "" : message).toString());
            response.addHeader("Cache-Control", "no-store");
            return response;
        } catch (Exception impossible) {
            return Nano.error(message == null ? "" : message);
        }
    }
}
