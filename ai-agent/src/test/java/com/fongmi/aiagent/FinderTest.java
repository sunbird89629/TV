package com.fongmi.aiagent;

import com.fongmi.aiagent.AiAgentHost.*;
import com.google.gson.JsonParser;
import org.junit.Test;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;

public class FinderTest {
    private final Site site = new Site("test", "站点");
    private final String query = "找一部悬疑片，必须90分钟以内";
    private Film film(String length) {
        return new Film("1", "电影", "2024", "悬疑", length, "", "");
    }

    @Test public void durationBoundary() {
        for (String value : List.of("89分钟", "90分钟"))
            assertEquals(0, Finder.classify(site,film(value),query,false).group());
        for (String value : List.of("90分钟01秒","101分钟"))
            assertEquals(1, Finder.classify(site,film(value),query,false).group());
        assertEquals(2, Finder.classify(site,film("更新至90集"),query,false).group());
        assertEquals(2, Finder.classify(site,film("89分钟"),query,true).group());
    }

    @Test public void rejectWrongYearAndTrailer() {
        assertFalse(Finder.same(new Finder.Candidate("电影","2023"),film("正片")));
        assertFalse(Finder.same(new Finder.Candidate("电影","2024"),film("预告片")));
    }

    @Test public void payloadAndCandidateIsolation() {
        var body = JsonParser.parseString(Finder.payload("demo",query)).getAsJsonObject();
        assertEquals(2,body.size());
        assertEquals(query,body.getAsJsonArray("messages").get(1).getAsJsonObject().get("content").getAsString());
        var result = Finder.parse("{films:[{title:'"+query+"'},{title:'https://invalid'},{title:'电影'},{title:'电影'}]}",query);
        assertEquals(List.of(new Finder.Candidate("电影","")),result);
    }

    private final List<Finder.State> states = new ArrayList<>();
    private final Finder finder = new Finder(new AiAgentHost() {
        public boolean current() { return true; }
        public List<Site> getSearchableSites() { return List.of(site); }
        public List<Film> search(Site s,String title) throws Exception {
            if (title.equals("失败")) throw new Exception();
            return List.of(film(""));
        }
        public Film getDetail(Site s,String id) { return film("89分钟"); }
    },states::add);

    private void run(long seconds) throws Exception {
        Deque<Finder.Job> jobs = new ArrayDeque<>();
        for(String title: List.of("电影","失败"))
            jobs.add(new Finder.Job(site,new Finder.Candidate(title,""),null));
        finder.verify(jobs,query,false,System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds));
    }

    @Test public void retainVerifiedWhenAnotherFails() throws Exception {
        run(2);
        Finder.State last = states.get(states.size()-1);
        assertTrue(last.done() && last.retry());
        assertEquals(1,last.hits().size());
        assertTrue(last.status().contains("失败（站点）"));
    }

    @Test public void timeout() throws Exception {
        run(0);
        assertTrue(states.get(states.size()-1).status().contains("未完成"));
    }

    @Test public void cancelledRoundCannotFinish() throws Exception {
        finder.cancel();
        run(1);
        assertFalse(states.stream().anyMatch(Finder.State::done));
    }
}
