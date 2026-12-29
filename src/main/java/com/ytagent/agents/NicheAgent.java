package com.ytagent.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.ai.Ai;
import com.ytagent.util.Json;
import com.ytagent.util.Log;
import com.ytagent.youtube.YouTubeData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Agent 1: finds and scores sub-niches using real YouTube data, then lets the AI pick the best one. */
public final class NicheAgent {
    private static final String NAME = "niche";

    private NicheAgent() {}

    public static ObjectNode run(String seed, List<String> formats) {
        Config c = Config.get();
        boolean web = c.bool("AI_WEB_RESEARCH", c.bool("CLAUDE_WEB_RESEARCH", true));
        Boolean shorts = formats.size() == 1 ? formats.get(0).equals("short") : null;

        Log.info(NAME, "Brainstorming sub-niches for: " + (seed.isBlank() ? "(auto-discover)" : seed));
        JsonNode ideas = Ai.askJson("""
                Seed niche: "%s"
                Target formats: %s
                Region: %s, language: %s

                %s
                Propose 8 specific, searchable YouTube sub-niches (as YouTube search queries, 2-5 words each)
                that suit a FACELESS channel made with stock footage + AI voiceover. Favor evergreen demand,
                high advertiser RPM, and topics where small channels can break out.

                JSON schema:
                {"queries":[{"query":"...","sub_niche":"...","why":"..."}],"trend_notes":"..."}
                """.formatted(seed.isBlank() ? "(none - discover profitable faceless niches)" : seed, formats,
                        c.str("REGION_CODE", "US"), c.str("LANGUAGE", "en"),
                        web ? "Use WebSearch to check what is trending right now in this space." : ""),
                "You are a YouTube growth strategist who finds profitable, under-served niches.", web, web ? 8 : 1);

        ArrayNode metrics = Json.array();
        Map<String, ArrayNode> perQuery = new HashMap<>();
        for (JsonNode q : ideas.path("queries")) {
            String query = q.path("query").asText();
            if (query.isBlank()) continue;
            try {
                ArrayNode videos = YouTubeData.searchVideos(query, 15, 120, shorts);
                perQuery.put(query, videos);
                ObjectNode m = metrics.addObject();
                m.put("query", query).put("sub_niche", q.path("sub_niche").asText());
                summarize(videos, m);
                m.set("sample_titles", titles(videos, 6));
                Log.info(NAME, "  %-40s median views %,d | channels %d".formatted(query,
                        m.path("median_views").asLong(), m.path("unique_channels").asInt()));
            } catch (RuntimeException e) {
                Log.warn(NAME, "search failed for '" + query + "': " + e.getMessage());
            }
        }
        if (metrics.isEmpty()) throw new IllegalStateException("No YouTube data found for any sub-niche");
        addOutlierScores(metrics, perQuery);

        Log.info(NAME, "Ranking niches with AI");
        JsonNode decision = Ai.askJson("""
                Seed niche: "%s". Target formats: %s.
                Live YouTube data for candidate sub-niches (last 120 days, top results by views):
                %s

                Metric guide: median_views = typical demand; unique_channels = how many channels win
                (more = less dominated); median_views_per_sub > 1 means small channels go viral (great sign).

                Score each sub-niche 1-10 on demand, competition (10 = easy), monetization and
                faceless/stock-footage feasibility, then choose ONE to target now.

                JSON schema:
                {"chosen":{"query":"...","sub_niche":"...","audience":"...","reason":"...","rpm_estimate":"$x-$y"},
                 "ranking":[{"query":"...","demand":0,"competition":0,"monetization":0,"feasibility":0,"total":0,"notes":"..."}]}
                """.formatted(seed, formats, Json.write(metrics)),
                "You are a data-driven YouTube niche analyst. Be decisive and concrete.", false, 1);

        ObjectNode out = Json.object();
        out.put("seed", seed);
        out.set("formats", Json.MAPPER.valueToTree(formats));
        out.put("data_source", YouTubeData.hasApiKey() ? "YouTube Data API v3" : "yt-dlp (no API key)");
        out.put("trend_notes", ideas.path("trend_notes").asText(""));
        out.set("candidates", metrics);
        out.set("chosen", decision.path("chosen"));
        out.set("ranking", decision.path("ranking"));
        Log.info(NAME, "Chosen niche: " + decision.path("chosen").path("sub_niche").asText()
                + " (" + decision.path("chosen").path("query").asText() + ")");
        return out;
    }

    static void summarize(ArrayNode videos, ObjectNode m) {
        List<Long> views = new ArrayList<>();
        List<String> channels = new ArrayList<>();
        long durationSum = 0;
        for (JsonNode v : videos) {
            views.add(v.path("views").asLong());
            channels.add(v.path("channel_id").asText(v.path("channel").asText()));
            durationSum += v.path("duration_s").asLong();
        }
        views.sort(Long::compare);
        m.put("results", videos.size());
        m.put("median_views", views.isEmpty() ? 0 : views.get(views.size() / 2));
        m.put("top_views", views.isEmpty() ? 0 : views.get(views.size() - 1));
        m.put("unique_channels", (int) channels.stream().distinct().count());
        m.put("avg_duration_s", videos.isEmpty() ? 0 : durationSum / videos.size());
    }

    private static ArrayNode titles(ArrayNode videos, int n) {
        ArrayNode out = Json.array();
        for (int i = 0; i < Math.min(n, videos.size()); i++) out.add(videos.get(i).path("title").asText());
        return out;
    }

    private static void addOutlierScores(ArrayNode metrics, Map<String, ArrayNode> perQuery) {
        if (!YouTubeData.hasApiKey() || perQuery.isEmpty()) return;
        Map<String, Long> subs = new HashMap<>();
        try {
            List<String> ids = new ArrayList<>();
            perQuery.values().forEach(vs -> vs.forEach(v -> ids.add(v.path("channel_id").asText())));
            YouTubeData.channelDetails(ids).forEach(ch -> subs.put(ch.path("id").asText(), ch.path("subscribers").asLong(0)));
        } catch (RuntimeException e) {
            Log.warn(NAME, "channel lookup failed: " + e.getMessage());
            return;
        }
        for (JsonNode m : metrics) {
            List<Double> ratios = new ArrayList<>();
            for (JsonNode v : perQuery.getOrDefault(m.path("query").asText(), Json.array())) {
                long s = subs.getOrDefault(v.path("channel_id").asText(), 0L);
                if (s > 0) ratios.add(v.path("views").asDouble() / s);
            }
            ratios.sort(Double::compare);
            ((ObjectNode) m).put("median_views_per_sub", ratios.isEmpty() ? 0 :
                    Math.round(ratios.get(ratios.size() / 2) * 100) / 100.0);
        }
    }
}
