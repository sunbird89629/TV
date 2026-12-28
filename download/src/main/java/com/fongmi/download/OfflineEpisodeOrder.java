package com.fongmi.download;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared episode naming and ordering rules for series episode lists and offline playback. */
final class OfflineEpisodeOrder {

    private static final Pattern EXPLICIT_NUMBER = Pattern.compile("第\\s*(\\d{1,4})\\s*[集话話期回]");
    private static final Pattern MARKED_NUMBER = Pattern.compile("(?i)\\b(?:episode|ep|e)\\.?\\s*(\\d{1,4})\\b");
    private static final Pattern BARE_NUMBER = Pattern.compile("(?<!\\d)(\\d{1,3})(?!\\d)");
    private static final Pattern GENERIC_TITLE =
            Pattern.compile("^(?:第\\s*)?(\\d+)(?:\\s*[集话話期回])?$");

    private OfflineEpisodeOrder() {
    }

    static String episodeName(OfflineSeriesStore.Series group, OfflineSeriesStore.Episode episode) {
        return episodeName(group == null ? null : group.title(), episode);
    }

    static String episodeName(String seriesTitle, OfflineSeriesStore.Episode episode) {
        String title = episode == null ? null : episode.title();
        if (title == null || title.trim().isEmpty()) return episode == null ? "" : episode.id();
        if (seriesTitle == null || seriesTitle.isEmpty()) return title;
        String prefix = seriesTitle + " · ";
        return title.startsWith(prefix) && title.length() > prefix.length()
                ? title.substring(prefix.length()) : title;
    }

    /**
     * Orders episodes by their parsed episode number while keeping non-numbered slots in place.
     * Mirrors the ordering used by {@link SeriesEpisodesActivity}.
     */
    static List<OfflineSeriesStore.Episode> order(String seriesTitle, List<OfflineSeriesStore.Episode> source) {
        List<OfflineSeriesStore.Episode> episodes = new ArrayList<>(source == null ? List.of() : source);
        List<Integer> slots = new ArrayList<>();
        List<NumberedEpisode> numbered = new ArrayList<>();
        for (int index = 0; index < episodes.size(); index++) {
            OfflineSeriesStore.Episode episode = episodes.get(index);
            int number = episodeNumber(episodeName(seriesTitle, episode));
            if (number < 0) continue;
            slots.add(index);
            numbered.add(new NumberedEpisode(number, episode));
        }
        if (numbered.size() < 2) return episodes;
        numbered.sort(Comparator.comparingInt(NumberedEpisode::number));
        for (int index = 0; index < slots.size(); index++) {
            episodes.set(slots.get(index), numbered.get(index).episode);
        }
        return episodes;
    }

    static int episodeNumber(String title) {
        if (title == null) return -1;
        int number = firstNumber(EXPLICIT_NUMBER, title);
        if (number >= 0) return number;
        number = firstNumber(MARKED_NUMBER, title);
        if (number >= 0) return number;
        Matcher matcher = BARE_NUMBER.matcher(title);
        int last = -1;
        while (matcher.find()) {
            int value = parseNumber(matcher.group(1));
            if (value >= 0) last = value;
        }
        return last;
    }

    /**
     * Separates generic episode labels (a bare number or a "第 N 集" style label, with or
     * without leading zeroes) from titles that carry their own meaning. Generic labels are
     * rendered from their normalized number only, while meaningful titles keep their text even
     * when they also contain an episode number (for example "特别篇 01").
     */
    static RowTitle rowTitle(String title) {
        String trimmed = title == null ? "" : title.trim();
        Matcher generic = GENERIC_TITLE.matcher(trimmed);
        if (generic.matches()) {
            int number = parseNumber(generic.group(1));
            if (number >= 0) return new RowTitle(trimmed, number, true);
        }
        return new RowTitle(trimmed, episodeNumber(trimmed), false);
    }

    private static int firstNumber(Pattern pattern, String title) {
        Matcher matcher = pattern.matcher(title);
        return matcher.find() ? parseNumber(matcher.group(1)) : -1;
    }

    private static int parseNumber(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private record NumberedEpisode(int number, OfflineSeriesStore.Episode episode) {
    }

    record RowTitle(String text, int number, boolean generic) {
    }
}
