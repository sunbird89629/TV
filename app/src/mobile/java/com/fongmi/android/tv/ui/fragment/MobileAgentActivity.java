package com.fongmi.android.tv.ui.fragment;

import com.fongmi.aiagent.AgentActivity;
import com.fongmi.aiagent.AiAgentHost;
import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Vod;
import java.util.List;

public final class MobileAgentActivity extends AgentActivity {
    @Override
    protected AiAgentHost host() {
        return new Adapter();
    }

    private static final class Adapter implements AiAgentHost {
        private final int subscription = VodConfig.getCid();

        public boolean current() {
            return subscription == VodConfig.getCid();
        }

        public List<Site> getSearchableSites() {
            return VodConfig.get().getSites().stream().filter(s -> s.isSearchable())
                    .map(s -> new Site(s.getKey(), s.getName())).toList();
        }

        private List<Film> films(Result result) throws Exception {
            if (!current() || result.isMalformed() || result.hasMsg()) throw new Exception();
            return result.getList().stream().filter(v -> !v.isAction() && !v.isFolder() && !v.getId().isEmpty())
                    .map(v -> new Film(v.getId(), v.getName(), v.getYear(), v.getTypeName(),
                            v.getRemarks(), v.getContent(), v.getPic())).toList();
        }

        public List<Film> search(Site site, String title) throws Exception {
            var source = VodConfig.get().getSite(site.key());
            if (!current() || !source.isSearchable()) throw new Exception();
            Result result = SiteApi.searchTitles(source, title);
            return films(result).stream().filter(f -> source.getCategories().isEmpty()
                    || source.getCategories().contains(f.type())).toList();
        }

        public Film getDetail(Site site, String id) throws Exception {
            if (!current()) throw new Exception();
            Result result = SiteApi.detailContent(site.key(), id);
            if (result.getList().isEmpty() || result.getVod().getFlags().isEmpty()) throw new Exception();
            return films(result).stream().filter(f -> id.equals(f.id())).findFirst().orElse(null);
        }
    }
}
