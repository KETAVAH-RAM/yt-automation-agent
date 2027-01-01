package com.ytagent.media;

import com.ytagent.Config;
import com.ytagent.util.Http;
import com.ytagent.util.Log;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Real motion: turns a generated still into a short video clip with an image-to-video model on Pollinations
 * (default P-Video, 0.02 pollen per second at 720p). Paid per second, so it is capped per video and switches
 * itself off for the rest of the run when the balance or key does not allow it (scenes then stay animated stills).
 */
public final class AiVideo {
    private static volatile String disabledReason;

    private AiVideo() {}

    /** VIDEO_MOTION: auto (on when a Pollinations key exists) | ai | off. */
    public static boolean enabled() {
        String mode = Config.get().str("VIDEO_MOTION", "auto").toLowerCase(Locale.ROOT);
        if (mode.equals("off") || mode.equals("false")) return false;
        return AiImages.hasToken() && disabledReason == null;
    }

    public static String status() {
        String mode = Config.get().str("VIDEO_MOTION", "auto").toLowerCase(Locale.ROOT);
        if (mode.equals("off") || mode.equals("false")) return "off (VIDEO_MOTION=off)";
        if (!AiImages.hasToken()) return "off (needs POLLINATIONS_TOKEN)";
        if (disabledReason != null) return "paused: " + disabledReason;
        Config c = Config.get();
        return c.str("VIDEO_MODEL", "prunaai/p-video") + " " + c.str("VIDEO_RESOLUTION", "720p")
                + ", max " + c.str("VIDEO_BUDGET_PER_VIDEO", "2") + " pollen per video";
    }

    /** Price per generated second for the configured model/resolution (used for the per-video budget). */
    public static double pricePerSecond() {
        Config c = Config.get();
        double base = c.num("VIDEO_PRICE_PER_SECOND", 0.02);
        return c.str("VIDEO_RESOLUTION", "720p").equals("1080p") ? base * 2 : base;
    }

    /** Whole seconds to request for a scene (the editor trims/loops to the exact length). */
    public static int clipSeconds(double sceneSeconds) {
        int max = (int) Config.get().num("VIDEO_MAX_SECONDS", 10);
        return (int) Math.max(1, Math.min(max, Math.ceil(sceneSeconds)));
    }

    /**
     * @param imageUrl public URL of the start frame
     * @return mp4 path, or null when motion is unavailable (caller keeps the still image)
     */
    public static Path animate(String imageUrl, String motionPrompt, int seconds, Config.Format f) {
        if (!enabled() || imageUrl == null) return null;
        Config c = Config.get();
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("model", c.str("VIDEO_MODEL", "prunaai/p-video"));
        q.put("image", imageUrl);
        q.put("duration", seconds);
        q.put("aspectRatio", f.height() > f.width() ? "9:16" : "16:9");
        String res = c.str("VIDEO_RESOLUTION", "720p");
        if (!res.equals("720p")) q.put("resolution", res);
        String url = "https://gen.pollinations.ai/video/"
                + URLEncoder.encode(motionPrompt, StandardCharsets.UTF_8).replace("+", "%20") + "?" + Http.query(q);
        Path out = c.dataDir().resolve("cache/ai-video").resolve(sha1(url) + ".mp4");
        if (Files.exists(out) && isMp4(out)) return out;
        try {
            Http.download(url, out, Map.of("Authorization", "Bearer " + c.str("POLLINATIONS_TOKEN", "")),
                    Duration.ofMinutes((long) c.num("VIDEO_TIMEOUT_MINUTES", 8)));
            if (isMp4(out)) return out;
            out.toFile().delete();
            Log.warn("motion", "video model returned no video, keeping the still image");
        } catch (Http.HttpException e) {
            if (e.status == 402 || e.status == 401 || e.status == 403) {
                disabledReason = e.getMessage().contains("QUEST_POLLEN_ONLY")
                        ? "key can only spend free Quest pollen - allow paid balance for this key and top up at https://enter.pollinations.ai"
                        : e.getMessage().contains("BALANCE") || e.getMessage().contains("BUDGET")
                        ? "not enough paid pollen balance / key budget - top up at https://enter.pollinations.ai"
                        : "HTTP " + e.status + " from the video API";
                Log.warn("motion", "Real motion paused for this session: " + disabledReason);
            } else {
                Log.warn("motion", "video clip failed, keeping the still image: " + e.getMessage());
            }
        } catch (RuntimeException e) {
            Log.warn("motion", "video clip failed, keeping the still image: " + e.getMessage());
        }
        return null;
    }

    /** Lets a new run try again after the user topped up (paused state is per session otherwise). */
    public static void resetPause() { disabledReason = null; }

    static boolean isMp4(Path p) {
        try (var in = Files.newInputStream(p)) {
            byte[] b = in.readNBytes(12);
            return b.length == 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p';
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static String sha1(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
