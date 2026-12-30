package com.fongmi.aiagent;

import com.fongmi.aiagent.AiAgentHost.*;
import com.google.gson.*;
import okhttp3.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.regex.*;

final class Finder {
    record Hit(Site site, Film film, int group, String reason) {}
    record State(List<Hit> hits, String status, boolean done, boolean retry) {}
    record Candidate(String title, String year) {}
    private static final ExecutorService WORK = Executors.newFixedThreadPool(4);
    private static final Set<String> BUSY = ConcurrentHashMap.newKeySet();
    private static final OkHttpClient HTTP = new OkHttpClient.Builder().followRedirects(false)
            .retryOnConnectionFailure(false).followSslRedirects(false).callTimeout(10, TimeUnit.SECONDS).build();
    private final AiAgentHost host;
    private final Consumer<State> render;
    private volatile Call call;
    private final ExecutorService coordinator = Executors.newSingleThreadExecutor();
    private final List<Hit> hits = new ArrayList<>();
    private final Set<String> failed = new LinkedHashSet<>();
    private final List<Future<?>> active = new CopyOnWriteArrayList<>();

    Finder(AiAgentHost host, Consumer<State> render) {
        this.host = host;
        this.render = render;
    }

    void cancel() {
        coordinator.shutdownNow();
        if (call != null) call.cancel();
        active.forEach(f -> f.cancel(true));
    }

    private void emit(String text, boolean done, boolean retry) {
        render.accept(new State(new ArrayList<>(hits), text, done, retry));
    }

    static String payload(String model, String query) {
        JsonArray messages = new JsonArray();
        for (String role : new String[]{"system", "user"}) {
            JsonObject row = new JsonObject();
            row.addProperty("role", role);
            row.addProperty("content", role.equals("user") ? query :
                    "推荐最多5部真实正片。只返回JSON对象，格式为{\"films\":[{\"title\":\"中文片名\",\"year\":\"上映年份\"}],\"hard\":[\"除片长外必须满足的条件原文\"]}。没有其他硬条件时hard为空数组。不要复述问题。");
            messages.add(row);
        }
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.add("messages", messages);
        return body.toString();
    }

    static List<Candidate> parse(String content, String query) {
        JsonObject obj = JsonParser.parseString(content.replaceAll("^`{3}(json)?|`{3}$", "").trim()).getAsJsonObject();
        List<Candidate> list = new ArrayList<>();
        for (JsonElement entry : obj.getAsJsonArray("films")) {
            JsonObject item = entry.getAsJsonObject();
            String title = item.get("title").getAsString().trim();
            String year = item.has("year") ? item.get("year").getAsString() : "";
            if (title.toLowerCase(Locale.ROOT).startsWith("http") || title.matches("[a-zA-Z]+:.*") || !title.matches("[\\p{L}\\p{N} ·：:！!？?，、.《》'’&-]{1,40}") || title.contains("http")
                    || title.equals(query) || title.matches(".*(帮我|想看|找一部|推荐|分钟以内).*")) continue;
            Candidate c = new Candidate(title, year.matches("[0-9]{4}") ? year : "");
            if (!list.contains(c)) list.add(c);
            if (list.size() == 5) break;
        }
        if (list.isEmpty()) throw new IllegalArgumentException();
        return list;
    }

    private JsonObject suggest(String url, String key, String model, String query) throws Exception {
        Request request = new Request.Builder().url(url.replaceAll("/+$", "") + "/chat/completions")
                .header("Authorization", "Bearer " + key)
                .post(RequestBody.create(payload(model, query), MediaType.get("application/json"))).build();
        call = HTTP.newCall(request);
        if (coordinator.isShutdown()) throw new InterruptedException();
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) throw new IllegalArgumentException();
            String content = JsonParser.parseString(response.peekBody(65536).string()).getAsJsonObject()
                    .getAsJsonArray("choices").get(0).getAsJsonObject().getAsJsonObject("message").get("content").getAsString().trim();
            return JsonParser.parseString(content.replaceAll("^`{3}(json)?|`{3}$", "").trim()).getAsJsonObject();
        }
    }

    static boolean same(Candidate c, Film f) {
        return f != null && c.title.equalsIgnoreCase(f.title().trim())
                && !(f.title()+f.remarks()).matches(".*(花絮|预告片|解说版|精彩片段).*")
                && !f.type().matches(".*(花絮|预告|解说|片段|短视频).*")
                && (c.year.isEmpty() || f.year().isEmpty() || c.year.equals(f.year()));
    }

    static Hit classify(Site site, Film f, String query, boolean uncertain) {
        Matcher limit = Pattern.compile("(\\d{1,3})\\s*分钟").matcher(query);
        Matcher time = Pattern.compile("(?:片长|正片时长|^)[：: ]*(\\d{1,3})\\s*分钟(?:(\\d+)秒)?").matcher(f.remarks());
        if (!time.find()) {
            time = Pattern.compile("(?:片长|正片时长)[：: ]*(\\d{1,3})\\s*分钟(?:(\\d+)秒)?").matcher(f.intro());
            if (!time.find()) time = null;
        }
        String reason = f.type() + " · " + (time == null ? "片长未知" : time.group());
        if (limit.find()) {
            if (time == null) uncertain = true;
            else {
                int seconds = Integer.parseInt(time.group(1))*60 + (time.group(2)==null ? 0 : Integer.parseInt(time.group(2)));
                int diff = seconds - Integer.parseInt(limit.group(1))*60;
                boolean near = (query.contains("左右") || query.contains("大约")) && !query.contains("必须");
                boolean minimum = query.contains("至少") || query.contains("以上") || query.contains("不低于");
                boolean exact = !query.matches(".*(以内|以下|不超过|最多|至少|以上|不低于|小于|少于).*");
                boolean strict = query.contains("小于") || query.contains("少于");
                if (near || exact ? diff != 0 : minimum ? diff < 0 : strict ? diff >= 0 : diff > 0)
                    return new Hit(site, f, 1, reason + "，与所需时长有差异");
            }
        } else if (query.matches(".*(小时|分钟|时长).*")) uncertain = true;
        for (String genre : List.of("悬疑","爱情","喜剧","恐怖","科幻","动画","动作","剧情","犯罪","纪录")) {
            if (query.contains(genre) && !f.type().contains(genre)) uncertain = true;
        }
        String remaining = query.replaceAll("必须[在 ]*[0-9]+ *分钟(以内|以下|以上)", "");
        if (remaining.contains("必须")) uncertain = true;
        if (query.contains("吓人")) {
            boolean scary = (f.type()+f.intro()).matches(".*(恐怖|血腥|惊悚).*");
            reason += scary ? "，类型或简介含惊悚线索" : "，惊吓程度未核实";
            if (scary && query.contains("不太吓人")) return new Hit(site, f, 1, reason);
        }
        return new Hit(site, f, uncertain ? 2 : 0, reason + (uncertain ? "，部分条件待核实" : "，已核对正片详情"));
    }

    record Job(Site site, Candidate candidate, String id) {
        String label() { return candidate.title + "（" + site.name() + "）"; }
    }

    void start(String url, String key, String model, String query) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        coordinator.submit(() -> {
            try {
                List<Site> sites = host.getSearchableSites();
                if (sites.isEmpty()) { emit("请先配置可搜索的片源", true, false); return; }
                JsonObject obj = suggest(url, key, model, query);
                List<Candidate> titles = parse(obj.toString(), query);
                Deque<Job> queue = new ArrayDeque<>();
                for (int i=0; i<titles.size(); i++)
                    for (int n=0; n<sites.size(); n++)
                        queue.add(new Job(sites.get(n), titles.get((i+n)%titles.size()), null));
                boolean uncertain = obj.getAsJsonArray("hard").size()>0;
                try {
                    verify(queue, query, uncertain, deadline);
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                } catch (Exception failure) {
                    if (!coordinator.isShutdown()) emit("片源核对未完成，请重试", true, true);
                }
            } catch (Exception e) {
                if (!coordinator.isShutdown()) emit("模型请求失败或未返回有效片名，请检查设置后重试", true, true);
            } finally {
                cancel();
            }
        });
    }

    void verify(Deque<Job> queue, String query, boolean uncertain, long deadline) throws Exception {
        Map<Job, Future<List<Film>>> running = new LinkedHashMap<>();
        Map<Job, Long> expiry = new HashMap<>();
        Set<String> seen = new HashSet<>();
        if (coordinator.isShutdown()) return;
        emit("正在核对片源…", false, false);
        while (!queue.isEmpty() || !running.isEmpty()) {
            if (coordinator.isShutdown()) return;
            if (!host.current()) { hits.clear(); emit("片源已切换，请重新查找", true, true); return; }
            if (System.nanoTime() >= deadline) break;
            for (var it=queue.iterator(); it.hasNext() && running.size()<4;) {
                Job job = it.next();
                if (!BUSY.add(job.site.key())) continue;
                it.remove();
                FutureTask<List<Film>> task = new FutureTask<>(() -> {
                    if (coordinator.isShutdown() || !host.current()) return List.of();
                    return job.id == null ? host.search(job.site, job.candidate.title)
                            : List.of(host.getDetail(job.site, job.id));
                }) {
                    @Override public void run() {
                        // Cancellation may precede execution or a plugin may ignore interruption.
                        try { super.run(); }
                        finally { BUSY.remove(job.site.key()); }
                    }
                };
                WORK.execute(task);
                active.add(task);
                running.put(job, task);
                expiry.put(job, System.nanoTime()+TimeUnit.SECONDS.toNanos(6));
            }
            for (var it=running.entrySet().iterator(); it.hasNext();) {
                var entry = it.next();
                Job job = entry.getKey();
                var task = entry.getValue();
                if (!task.isDone() && System.nanoTime()<expiry.get(job)) continue;
                it.remove();
                active.remove(task);
                try {
                    if (!task.isDone() || System.nanoTime() >= expiry.get(job)) { task.cancel(true); throw new TimeoutException(); }
                    for (Film f : task.get()) {
                        if (!same(job.candidate, f)) continue;
                        if (job.id == null) {
                            if (seen.add(job.site.key()+"\n"+f.id())) queue.addFirst(new Job(job.site, job.candidate, f.id()));
                        } else {
                            hits.add(classify(job.site, f, query, uncertain));
                            emit("正在核对片源…", false, false);
                        }
                    }
                } catch (Exception e) { failed.add(job.label()); }
            }
            if (!running.isEmpty() || !queue.isEmpty()) Thread.sleep(40);
        }
        queue.forEach(j -> failed.add(j.label()));
        running.keySet().forEach(j -> failed.add(j.label()));
        String status = hits.isEmpty() ? "首屏候选暂无已核实正片" : "已核对 " + hits.size() + " 条片源详情（仅搜索首页）";
        if (coordinator.isShutdown()) return;
        if (!host.current()) {
            hits.clear();
            emit("片源已切换，请重新查找", true, true);
            return;
        }
        if (!failed.isEmpty()) status += "\n未完成：" + String.join("、", failed);
        emit(status, true, !failed.isEmpty());
    }
}
