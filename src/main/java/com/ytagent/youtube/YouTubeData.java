package com.ytagent.youtube;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.util.Http;
import com.ytagent.util.Json;
import com.ytagent.util.Log;
import com.ytagent.util.Proc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Read-only YouTube research. Uses the free YouTube Data API v3 when YOUTUBE_API_KEY is set
 * (10,000 quota units/day; a search costs 100), otherwise falls back to keyless yt-dlp.
 */
public final class YouTubeData {
    private static final String API = "https://www.googleapis.com/youtube/v3/";
    private static final Pattern ISO_DURATION =
            Pattern.compile("P(?:(\\d+)D)?T?(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?");

    private YouTubeData() {}

    static String key() { return Config.get().str("YOUTUBE_API_KEY", ""); }

    public static boolean hasApiKey() { return !key().isEmpty(); }

    static Path ytdlp() { return Config.get().path("YTDLP_PATH", "tools/yt-dlp.exe"); }

    /** Lets yt-dlp's curl backend trust the Windows certificate store (needed behind TLS-inspecting proxies). */
    static Map<String, String> ytdlpEnv() {
        Path bundle = Config.get().path("CA_BUNDLE", "tools/ca-bundle.pem");
        if (!Files.exists(bundle)) return Map.of();
        return Map.of("SSL_CERT_FILE", bundle.toString(), "CURL_CA_BUNDLE", bundle.toString(),
                "REQUESTS_CA_BUNDLE", bundle.toString());
    }

    public static int isoSeconds(String iso) {
        Matcher m = ISO_DURATION.matcher(iso == null ? "" : iso);
        if (!m.matches()) return 0;
        int[] g = new int[4];
        for (int i = 0; i < 4; i++) g[i] = m.group(i + 1) == null ? 0 : Integer.parseInt(m.group(i + 1));
        return g[0] * 86400 + g[1] * 3600 + g[2] * 60 + g[3];
    }

    private static JsonNode api(String endpoint, Map<String, Object> params) {
        Map<String, Object> p = new LinkedHashMap<>(params);
        p.put("key", key());
        return Http.getJson(API + endpoint + "?" + Http.query(p), null);
    }

    /** Top recent videos for a query. shorts: true = under 4 min, false = 4-20 min, null = any. */
    public static ArrayNode searchVideos(String q, int limit, int days, Boolean shorts) {
        if (!hasApiKey()) return ytdlpSearch(q, limit);
        Config c = Config.get();
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("part", "id");
        p.put("q", q);
        p.put("type", "video");
        p.put("maxResults", Math.min(limit, 50));
        p.put("order", "viewCount");
        p.put("regionCode", c.str("REGION_CODE", "US"));
        p.put("relevanceLanguage", c.str("LANGUAGE", "en"));
        p.put("publishedAfter", Instant.now().minus(days, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString());
        if (shorts != null) p.put("videoDuration", shorts ? "short" : "medium");
        List<String> ids = new ArrayList<>();
        api("search", p).path("items").forEach(i -> ids.add(i.path("id").path("videoId").asText()));
        return videoDetails(ids);
    }

    public static ArrayNode videoDetails(List<String> ids) {
        ArrayNode out = Json.array();
        for (int i = 0; i < ids.size(); i += 50) {
            List<String> chunk = ids.subList(i, Math.min(ids.size(), i + 50));
            JsonNode resp = api("videos", Map.of("part", "snippet,statistics,contentDetails", "id", String.join(",", chunk)));
            for (JsonNode item : resp.path("items")) {
                JsonNode sn = item.path("snippet"), st = item.path("statistics");
                ObjectNode v = out.addObject();
                v.put("id", item.path("id").asText());
                v.put("title", sn.path("title").asText());
                v.put("channel", sn.path("channelTitle").asText());
                v.put("channel_id", sn.path("channelId").asText());
                v.put("published_at", sn.path("publishedAt").asText());
                ArrayNode tags = v.putArray("tags");
                int n = 0;
                for (JsonNode t : sn.path("tags")) if (n++ < 12) tags.add(t.asText());
                v.put("views", st.path("viewCount").asLong(0));
                v.put("likes", st.path("likeCount").asLong(0));
                v.put("comments", st.path("commentCount").asLong(0));
                v.put("duration_s", isoSeconds(item.path("contentDetails").path("duration").asText()));
                v.put("url", "https://www.youtube.com/watch?v=" + item.path("id").asText());
            }
        }
        return out;
    }

    public static ArrayNode channelDetails(List<String> channelIds) {
        List<String> ids = new ArrayList<>(new LinkedHashSet<>(channelIds));
        ids.removeIf(String::isBlank);
        ArrayNode out = Json.array();
        if (!hasApiKey()) {
            ids.forEach(id -> out.addObject().put("id", id).put("url", "https://www.youtube.com/channel/" + id));
            return out;
        }
        for (int i = 0; i < ids.size(); i += 50) {
            List<String> chunk = ids.subList(i, Math.min(ids.size(), i + 50));
            for (JsonNode item : api("channels", Map.of("part", "snippet,statistics", "id", String.join(",", chunk))).path("items")) {
                JsonNode st = item.path("statistics");
                ObjectNode ch = out.addObject();
                ch.put("id", item.path("id").asText());
                ch.put("title", item.path("snippet").path("title").asText());
                if (!st.path("hiddenSubscriberCount").asBoolean()) ch.put("subscribers", st.path("subscriberCount").asLong());
                ch.put("video_count", st.path("videoCount").asLong());
                ch.put("total_views", st.path("viewCount").asLong());
                ch.put("url", "https://www.youtube.com/channel/" + item.path("id").asText());
            }
        }
        return out;
    }

    public static ArrayNode channelTopVideos(String channelId, int limit) {
        if (hasApiKey()) {
            List<String> ids = new ArrayList<>();
            api("search", Map.of("part", "id", "channelId", channelId, "type", "video", "order", "viewCount",
                    "maxResults", limit)).path("items").forEach(i -> ids.add(i.path("id").path("videoId").asText()));
            return videoDetails(ids);
        }
        ArrayNode all = ytdlpFlat("https://www.youtube.com/channel/" + channelId + "/videos", limit * 3);
        List<JsonNode> sorted = new ArrayList<>();
        all.forEach(sorted::add);
        sorted.sort((a, b) -> Long.compare(b.path("views").asLong(), a.path("views").asLong()));
        ArrayNode out = Json.array();
        sorted.stream().limit(limit).forEach(out::add);
        return out;
    }

    private static ArrayNode ytdlpSearch(String q, int limit) {
        return ytdlpFlat("ytsearch" + limit + ":" + q, limit);
    }

    private static ArrayNode ytdlpFlat(String target, int limit) {
        ArrayNode out = Json.array();
        if (!Files.exists(ytdlp())) {
            Log.warn("youtube", "No YOUTUBE_API_KEY and yt-dlp not found; run setup.ps1");
            return out;
        }
        Proc.Result r = Proc.run(List.of(ytdlp().toString(), "--compat-options", "no-certifi", "--flat-playlist", "-J",
                "--no-warnings", "--playlist-end", String.valueOf(limit), target), null, null, ytdlpEnv(), Duration.ofMinutes(3));
        if (!r.ok()) {
            Log.warn("youtube", "yt-dlp failed: " + r.stderr().lines().reduce((a, b) -> b).orElse(""));
            return out;
        }
        for (JsonNode e : Json.parse(r.stdout()).path("entries")) {
            if (e.path("id").asText().isEmpty()) continue;
            ObjectNode v = out.addObject();
            v.put("id", e.path("id").asText());
            v.put("title", e.path("title").asText());
            v.put("channel", e.path("channel").asText(e.path("uploader").asText()));
            v.put("channel_id", e.path("channel_id").asText());
            v.put("views", e.path("view_count").asLong(0));
            v.put("duration_s", e.path("duration").asInt(0));
            v.put("url", "https://www.youtube.com/watch?v=" + e.path("id").asText());
        }
        return out;
    }

    /** Auto-captions via yt-dlp (free, best effort). Returns "" when unavailable. */
    public static String transcript(String videoId, int maxChars) {
        if (!Files.exists(ytdlp())) return "";
        Path dir = Config.get().tmpDir().resolve("subs-" + videoId);
        try {
            Files.createDirectories(dir);
            String lang = Config.get().str("LANGUAGE", "en");
            Proc.run(List.of(ytdlp().toString(), "--compat-options", "no-certifi", "--skip-download",
                    "--write-auto-subs", "--write-subs",
                    "--sub-langs", lang + "," + lang + "-orig", "--sub-format", "vtt", "--no-warnings",
                    "-o", dir.resolve("s").toString(), "https://www.youtube.com/watch?v=" + videoId),
                    null, null, ytdlpEnv(), Duration.ofMinutes(2));
            try (Stream<Path> files = Files.list(dir)) {
                Path vtt = files.filter(f -> f.toString().endsWith(".vtt")).findFirst().orElse(null);
                if (vtt == null) return "";
                return vttToText(Files.readString(vtt), maxChars);
            }
        } catch (IOException | RuntimeException e) {
            return "";
        } finally {
            try (Stream<Path> files = Files.list(dir)) {
                files.forEach(f -> f.toFile().delete());
                Files.deleteIfExists(dir);
            } catch (IOException ignored) { }
        }
    }

    public static String vttToText(String vtt, int maxChars) {
        StringBuilder sb = new StringBuilder();
        String prev = "";
        for (String line : vtt.split("\\R")) {
            String s = line.replaceAll("<[^>]+>", "").strip();
            if (s.isEmpty() || s.contains("-->") || s.startsWith("WEBVTT") || s.startsWith("Kind:")
                    || s.startsWith("Language:") || s.matches("\\d+") || s.equals(prev)) continue;
            sb.append(s).append(' ');
            prev = s;
            if (sb.length() >= maxChars) break;
        }
        return sb.toString().strip();
    }
}
