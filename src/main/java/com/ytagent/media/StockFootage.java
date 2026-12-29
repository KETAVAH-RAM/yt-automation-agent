package com.ytagent.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.ytagent.Config;
import com.ytagent.util.Http;
import com.ytagent.util.Log;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Free, commercially usable stock footage from Pexels and Pixabay (both need a free API key). */
public final class StockFootage {
    public record Clip(String source, String url, String pageUrl, int width, int height) {}

    private StockFootage() {}

    public static boolean available() {
        Config c = Config.get();
        return !c.str("PEXELS_API_KEY", "").isEmpty() || !c.str("PIXABAY_API_KEY", "").isEmpty();
    }

    /** Finds candidate clips for a visual query, best first. */
    public static List<Clip> search(String query, Config.Format format) {
        List<Clip> clips = new ArrayList<>();
        try {
            clips.addAll(pexels(query, format));
        } catch (RuntimeException e) {
            Log.warn("stock", "Pexels: " + e.getMessage());
        }
        if (clips.size() < 3) {
            try {
                clips.addAll(pixabay(query, format));
            } catch (RuntimeException e) {
                Log.warn("stock", "Pixabay: " + e.getMessage());
            }
        }
        return clips;
    }

    private static List<Clip> pexels(String query, Config.Format f) {
        String key = Config.get().str("PEXELS_API_KEY", "");
        if (key.isEmpty()) return List.of();
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("query", query);
        p.put("orientation", f.orientation());
        p.put("size", "medium");
        p.put("per_page", 10);
        JsonNode resp = Http.getJson("https://api.pexels.com/videos/search?" + Http.query(p), Map.of("Authorization", key));
        List<Clip> out = new ArrayList<>();
        int minSide = Math.min(f.width(), f.height());
        for (JsonNode v : resp.path("videos")) {
            JsonNode best = null;
            for (JsonNode file : v.path("video_files")) {
                if (!"video/mp4".equals(file.path("file_type").asText())) continue;
                int side = Math.min(file.path("width").asInt(), file.path("height").asInt());
                if (side < minSide * 0.6) continue;
                // smallest file that still covers the target well -> faster downloads
                if (best == null || side < Math.min(best.path("width").asInt(), best.path("height").asInt())) best = file;
            }
            if (best != null) {
                out.add(new Clip("pexels", best.path("link").asText(), v.path("url").asText(),
                        best.path("width").asInt(), best.path("height").asInt()));
            }
        }
        return out;
    }

    private static List<Clip> pixabay(String query, Config.Format f) {
        String key = Config.get().str("PIXABAY_API_KEY", "");
        if (key.isEmpty()) return List.of();
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("key", key);
        p.put("q", query.length() > 100 ? query.substring(0, 100) : query);
        p.put("per_page", 10);
        p.put("safesearch", "true");
        JsonNode resp = Http.getJson("https://pixabay.com/api/videos/?" + Http.query(p), null);
        List<Clip> out = new ArrayList<>();
        for (JsonNode hit : resp.path("hits")) {
            JsonNode vids = hit.path("videos");
            JsonNode pick = vids.path("large").path("url").asText().isEmpty() ? vids.path("medium") : vids.path("large");
            if (pick.path("url").asText().isEmpty()) continue;
            out.add(new Clip("pixabay", pick.path("url").asText(), hit.path("pageURL").asText(),
                    pick.path("width").asInt(), pick.path("height").asInt()));
        }
        boolean portrait = f.height() > f.width();
        out.sort((a, b) -> Boolean.compare((b.height() > b.width()) == portrait, (a.height() > a.width()) == portrait));
        return out;
    }

    /** Downloads a clip into the shared cache (skips if cached). */
    public static Path download(Clip clip) {
        Path cache = Config.get().dataDir().resolve("cache/stock").resolve(sha1(clip.url()) + ".mp4");
        if (!Files.exists(cache)) Http.download(clip.url(), cache);
        return cache;
    }

    /** Picks up to {@code count} clips for a query, avoiding ones already used in this video. */
    public static List<Path> fetch(String query, Config.Format format, int count, Set<String> used, List<String> credits) {
        List<Path> paths = new ArrayList<>();
        for (Clip clip : search(query, format)) {
            if (paths.size() >= count) break;
            if (!used.add(clip.url())) continue;
            try {
                paths.add(download(clip));
                credits.add(clip.source() + ": " + clip.pageUrl());
            } catch (RuntimeException e) {
                Log.warn("stock", "download failed: " + e.getMessage());
            }
        }
        return paths;
    }

    private static String sha1(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
