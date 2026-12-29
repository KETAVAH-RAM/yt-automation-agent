package com.ytagent.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.ai.Ai;
import com.ytagent.util.Json;
import com.ytagent.util.Log;
import com.ytagent.youtube.YouTubeData;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Agent 2: studies the top channels in the chosen niche and turns their patterns into video ideas. */
public final class CompetitorAgent {
    private static final String NAME = "competitor";

    private CompetitorAgent() {}

    public static ObjectNode run(JsonNode research, int ideaCount) {
        JsonNode chosen = research.path("chosen");
        String query = chosen.path("query").asText(research.path("seed").asText());
        List<String> formats = new ArrayList<>();
        research.path("formats").forEach(f -> formats.add(f.asText()));

        Log.info(NAME, "Finding top competitors for: " + query);
        ArrayNode videos = YouTubeData.searchVideos(query, 30, 365, null);

        Map<String, long[]> byChannel = new LinkedHashMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        for (JsonNode v : videos) {
            String id = v.path("channel_id").asText();
            if (id.isBlank()) continue;
            names.putIfAbsent(id, v.path("channel").asText());
            byChannel.computeIfAbsent(id, k -> new long[2]);
            byChannel.get(id)[0] += v.path("views").asLong();
            byChannel.get(id)[1]++;
        }
        List<String> top = byChannel.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]))
                .limit(5).map(Map.Entry::getKey).toList();

        ArrayNode channels = Json.array();
        Map<String, JsonNode> details = new LinkedHashMap<>();
        try {
            YouTubeData.channelDetails(top).forEach(ch -> details.put(ch.path("id").asText(), ch));
        } catch (RuntimeException e) {
            Log.warn(NAME, "channel details failed: " + e.getMessage());
        }
        for (String id : top) {
            ObjectNode ch = channels.addObject();
            ch.put("id", id).put("name", names.get(id)).put("views_in_niche", byChannel.get(id)[0]);
            if (details.containsKey(id)) {
                ch.put("subscribers", details.get(id).path("subscribers").asLong(0));
                ch.put("video_count", details.get(id).path("video_count").asLong(0));
            }
            try {
                ArrayNode tv = YouTubeData.channelTopVideos(id, 6);
                ArrayNode slim = ch.putArray("top_videos");
                tv.forEach(v -> slim.addObject().put("title", v.path("title").asText())
                        .put("views", v.path("views").asLong()).put("duration_s", v.path("duration_s").asInt()));
            } catch (RuntimeException e) {
                Log.warn(NAME, "top videos failed for " + names.get(id) + ": " + e.getMessage());
            }
            Log.info(NAME, "  competitor: " + names.get(id));
        }

        ArrayNode transcripts = Json.array();
        for (int i = 0; i < Math.min(3, videos.size()); i++) {
            JsonNode v = videos.get(i);
            String text = YouTubeData.transcript(v.path("id").asText(), 2500);
            if (!text.isEmpty()) {
                transcripts.addObject().put("title", v.path("title").asText()).put("views", v.path("views").asLong())
                        .put("transcript_excerpt", text);
            }
        }
        Log.info(NAME, "Collected " + transcripts.size() + " transcripts; analysing with AI");

        ArrayNode topVideos = Json.array();
        for (int i = 0; i < Math.min(20, videos.size()); i++) {
            JsonNode v = videos.get(i);
            topVideos.addObject().put("title", v.path("title").asText()).put("channel", v.path("channel").asText())
                    .put("views", v.path("views").asLong()).put("duration_s", v.path("duration_s").asInt());
        }

        JsonNode analysis = Ai.askJson("""
                Niche: %s (%s). Audience: %s.
                Formats we will publish: %s.

                Top videos in the niche (last 12 months):
                %s

                Top competitor channels and their best videos:
                %s

                Transcript excerpts of the best performers (study their hooks and pacing):
                %s

                Analyse the competition, then propose %d NEW video ideas that exploit content gaps and
                proven patterns without copying anyone. Each idea must be doable with stock footage +
                voiceover (no face, no gameplay, no copyrighted clips). Set format_fit to "short",
                "long" or "both".

                JSON schema:
                {"competitors":[{"name":"...","strengths":"...","weaknesses":"...","style":"..."}],
                 "title_patterns":["..."],"hook_patterns":["..."],"thumbnail_patterns":["..."],
                 "content_gaps":["..."],
                 "video_ideas":[{"title":"...","angle":"...","hook":"...","why_it_wins":"...",
                                 "format_fit":"short|long|both","keywords":["..."]}]}
                """.formatted(chosen.path("sub_niche").asText(query), query, chosen.path("audience").asText("general"),
                        formats, Json.write(topVideos), Json.write(channels), Json.write(transcripts),
                        Math.max(ideaCount + 2, 4)),
                "You are a sharp YouTube competitor analyst and content strategist.", false, 1);

        ObjectNode out = (ObjectNode) analysis;
        out.set("channels", channels);
        out.set("top_videos", topVideos);
        Log.info(NAME, "Generated " + out.path("video_ideas").size() + " video ideas");
        return out;
    }

    /** Picks the best ideas for a format (ideas are returned best-first by the AI). */
    public static List<JsonNode> ideasFor(JsonNode competitors, String format, int count) {
        List<JsonNode> fit = new ArrayList<>(), rest = new ArrayList<>();
        for (JsonNode idea : competitors.path("video_ideas")) {
            String f = idea.path("format_fit").asText("both");
            (f.equals(format) || f.equals("both") ? fit : rest).add(idea);
        }
        fit.addAll(rest);
        return fit.subList(0, Math.min(count, fit.size()));
    }
}
