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
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Free AI images from Pollinations.ai. Without a key the free tier allows 1 image per 45 s per network,
 * so requests are paced automatically; a free POLLINATIONS_TOKEN removes the wait.
 * The editor animates the stills with zoom/pan motion so scenes never look static.
 */
public final class AiImages {
    private static final Pattern RETRY_AFTER = Pattern.compile("(?i)retry after (\\d+)\\s*s");
    private static long lastRequestAt;

    private AiImages() {}

    public static boolean enabled() { return Config.get().bool("AI_IMAGES", true); }

    public static boolean hasToken() { return !Config.get().str("POLLINATIONS_TOKEN", "").isEmpty(); }

    public static synchronized Path generate(String prompt, Config.Format f, long seed) {
        Config c = Config.get();
        String style = c.str("IMAGE_STYLE", "cinematic, highly detailed, dramatic lighting, vibrant colors, sharp focus");
        String full = (prompt.strip() + ", " + style + ", no text, no watermark, no logo").replaceAll("\\s+", " ");
        // Slightly taller than needed: the editor crops the bottom strip where a watermark may appear.
        int w = f.width(), h = (int) Math.round(f.height() * 1.08);
        String encoded = URLEncoder.encode(full, StandardCharsets.UTF_8).replace("+", "%20");
        // With a (free) key: the newer API and a strong prompt-following model (Z-Image Turbo, 60 req/min).
        // Without one: the classic keyless endpoint, which only runs the small "sana" model at 1 image / 45 s.
        String url = hasToken()
                ? "https://gen.pollinations.ai/image/" + encoded + "?" + Http.query(Map.of("width", w, "height", h,
                        "seed", Math.abs(seed % 1_000_000), "nologo", "true", "model", c.str("IMAGE_MODEL", "zimage")))
                : "https://image.pollinations.ai/prompt/" + encoded + "?" + Http.query(Map.of("width", w, "height", h,
                        "seed", Math.abs(seed % 1_000_000), "nologo", "true"));
        Path out = c.dataDir().resolve("cache/ai-images").resolve(sha1(url) + ".jpg");
        if (Files.exists(out) && Http.isImage(out)) return out;

        Map<String, String> headers = hasToken()
                ? Map.of("Authorization", "Bearer " + c.str("POLLINATIONS_TOKEN", "")) : Map.of();
        long gapMs = hasToken() ? 0 : (long) (c.num("POLLINATIONS_FREE_DELAY_SECONDS", 46) * 1000);
        RuntimeException last = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            long wait = lastRequestAt + gapMs - System.currentTimeMillis();
            if (wait > 0) {
                Log.info("images", "free tier pacing: waiting %ds (add POLLINATIONS_TOKEN to skip)".formatted(wait / 1000 + 1));
                sleep(wait);
            }
            lastRequestAt = System.currentTimeMillis();
            try {
                java.net.http.HttpHeaders resp = Http.downloadWithHeaders(url, out, headers, Duration.ofMinutes(3));
                if (Http.isImage(out)) {
                    // Remember the public media URL: image-to-video models need the start frame as a URL.
                    resp.firstValue("link").map(AiImages::linkUrl).ifPresent(u -> {
                        try {
                            Files.writeString(urlFile(out), u);
                        } catch (java.io.IOException ignored) {
                            // only needed for video motion
                        }
                    });
                    return out;
                }
                out.toFile().delete();
                last = new IllegalStateException("Pollinations returned a non-image response");
            } catch (Http.HttpException e) {
                last = e;
                Matcher m = RETRY_AFTER.matcher(String.valueOf(e.getMessage()));
                if ((e.status == 402 || e.status == 429) && m.find()) {
                    lastRequestAt = System.currentTimeMillis() + Long.parseLong(m.group(1)) * 1000 + 2000 - gapMs;
                    Log.info("images", "rate limited, retrying in " + (Long.parseLong(m.group(1)) + 2) + "s");
                    continue;
                }
            } catch (RuntimeException e) {
                last = e;
            }
            Log.warn("images", "attempt " + (attempt + 1) + " failed: " + shortMsg(last));
            sleep(5000L * (attempt + 1));
        }
        throw new IllegalStateException("AI image failed: " + shortMsg(last));
    }

    static Path urlFile(Path image) { return image.resolveSibling(image.getFileName() + ".url"); }

    /** `<https://media.pollinations.ai/abc>; rel="enclosure"` -> https://media.pollinations.ai/abc */
    static String linkUrl(String header) {
        Matcher m = Pattern.compile("<([^>]+)>").matcher(header);
        return m.find() ? m.group(1) : header.strip();
    }

    /** Public URL of a generated image (for image-to-video), or null if unknown. */
    public static String publicUrl(Path image) {
        try {
            Path f = urlFile(image);
            return Files.exists(f) ? Files.readString(f).strip() : null;
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private static String shortMsg(RuntimeException e) {
        String m = String.valueOf(e.getMessage());
        return m.replaceAll("https://image\\.pollinations\\.ai/prompt/\\S+", "pollinations");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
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
