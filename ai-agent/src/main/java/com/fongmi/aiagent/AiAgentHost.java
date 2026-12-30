package com.fongmi.aiagent;

import java.util.List;

public interface AiAgentHost {
    record Site(String key, String name) {}
    record Film(String id, String title, String year, String type, String remarks, String intro, String poster) {}
    List<Site> getSearchableSites();
    List<Film> search(Site site, String title) throws Exception;
    Film getDetail(Site site, String id) throws Exception;
    boolean current();
}
