package com.fongmi.download;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure duplicate-title labelling for the download centre. Rows with a unique title stay clean;
 * rows that share a title get a weakened auxiliary hint using their real line/quality metadata
 * when that metadata is distinct. Otherwise a neutral ordinal fallback tells the two entries
 * apart without pretending to name a source or line.
 */
final class DownloadCenterLabels {

    private DownloadCenterLabels() {
    }

    /**
     * A hint for one row, or {@code null} when the row title is unique. {@code metadata} is the
     * trimmed, safe line/quality text when it is unique among the duplicate rows; otherwise
     * {@code ordinal} is the 1-based position among rows sharing the same title.
     */
    record Hint(String metadata, int ordinal) {
        boolean isFallback() {
            return metadata == null;
        }
    }

    static Hint[] hints(List<String> titles, List<String> details) {
        int size = titles == null ? 0 : titles.size();
        Hint[] result = new Hint[size];
        if (size == 0) return result;
        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            String key = normalize(titles.get(i));
            List<Integer> group = groups.get(key);
            if (group == null) {
                group = new ArrayList<>();
                groups.put(key, group);
            }
            group.add(i);
        }
        for (List<Integer> group : groups.values()) {
            if (group.size() < 2) continue;
            Map<String, Integer> detailCounts = new HashMap<>();
            for (int index : group) {
                String detail = detailAt(details, index);
                if (!detail.isEmpty()) detailCounts.merge(detail, 1, Integer::sum);
            }
            int ordinal = 0;
            for (int index : group) {
                ordinal++;
                String detail = detailAt(details, index);
                if (!detail.isEmpty() && detailCounts.getOrDefault(detail, 0) == 1) {
                    result[index] = new Hint(detail, 0);
                } else {
                    result[index] = new Hint(null, ordinal);
                }
            }
        }
        return result;
    }

    private static String detailAt(List<String> details, int index) {
        return details == null || index >= details.size() ? "" : normalize(details.get(index));
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }
}
