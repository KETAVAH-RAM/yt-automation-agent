package com.ytagent.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.ytagent.Config;
import com.ytagent.util.Http;
import com.ytagent.util.Log;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

/**
 * Background music. MUSIC_SOURCE: auto (Freesound CC0 if FREESOUND_API_KEY is set, else assets/music),
 * freesound, local, none. Only CC0 (public domain) tracks are used so monetized uploads stay safe.
 */
public final class Music {
    public record Track(Path file, String credit) {}

    private Music() {}

    public static Track pick(String mood, double minSeconds) {
        Config c = Config.get();
        String source = c.str("MUSIC_SOURCE", "auto").toLowerCase();
        if (source.equals("none")) return null;
        boolean hasKey = !c.str("FREESOUND_API_KEY", "").isEmpty();
        if ((source.equals("freesound") || source.equals("auto")) && hasKey) {
            try {
                Track t = freesound(mood == null || mood.isBlank() ? "background" : mood, minSeconds);
                if (t != null) return t;
            } catch (RuntimeException e) {
                Log.warn("music", "Freesound failed, using local music: " + e.getMessage());
            }
        }
        return local();
    }

    static Track local() {
        Path folder = Config.get().root.resolve("assets/music");
        if (!Files.isDirectory(folder)) return null;
        try (Stream<Path> s = Files.list(folder)) {
            List<Path> tracks = s.filter(p -> p.toString().matches("(?i).*\\.(mp3|wav|m4a|ogg)$")).toList();
            return tracks.isEmpty() ? null : new Track(tracks.get(new Random().nextInt(tracks.size())), "");
        } catch (IOException e) {
            return null;
        }
    }

    private static Track freesound(String mood, double minSeconds) {
        Config c = Config.get();
        List<JsonNode> hits = search(mood + " music", minSeconds);
        if (hits.isEmpty()) hits = search(mood.split("\\s+")[0] + " music", minSeconds);
        if (hits.isEmpty()) hits = search("background music loop", 30);
        if (hits.isEmpty()) return null;
        JsonNode hit = hits.get(new Random().nextInt(Math.min(5, hits.size())));
        String url = hit.path("previews").path("preview-hq-mp3").asText();
        Path file = c.dataDir().resolve("cache/music/freesound-" + hit.path("id").asText() + ".mp3");
        if (!Files.exists(file)) Http.download(url, file);
        String credit = "Music: \"" + hit.path("name").asText() + "\" by " + hit.path("username").asText()
                + " (CC0) https://freesound.org/s/" + hit.path("id").asText() + "/";
        Log.info("music", "Picked " + hit.path("name").asText() + " for mood '" + mood + "'");
        return new Track(file, credit);
    }

    private static List<JsonNode> search(String query, double minSeconds) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("query", query);
        p.put("filter", "license:\"Creative Commons 0\" duration:[" + (int) Math.min(minSeconds, 240) + " TO 900]");
        p.put("fields", "id,name,username,previews,license,duration");
        p.put("sort", "rating_desc");
        p.put("page_size", 15);
        p.put("token", Config.get().str("FREESOUND_API_KEY", ""));
        JsonNode r = Http.getJson("https://freesound.org/apiv2/search/text/?" + Http.query(p), null);
        List<JsonNode> out = new ArrayList<>();
        r.path("results").forEach(out::add);
        return out;
    }
}
