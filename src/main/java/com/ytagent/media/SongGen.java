package com.ytagent.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.util.Http;
import com.ytagent.util.Json;
import com.ytagent.util.Log;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Songs with vocals from ACE-Step 1.5 (MIT/Apache, 50+ languages) through its local REST API.
 * Runs on a PC with a GPU (4 GB+ VRAM). Install once with setup-songs.ps1; the server is started on demand.
 */
public final class SongGen {
    private SongGen() {}

    static String url() { return Config.get().str("ACESTEP_URL", "http://127.0.0.1:8001").replaceAll("/+$", ""); }

    static Path home() { return Config.get().path("ACESTEP_DIR", "tools/acestep"); }

    public static boolean installed() { return Files.exists(home().resolve("start_api_server.bat")); }

    /** SONGS_ENABLED is set by the hardware profile (GPU + installed) or pinned in .env. */
    public static boolean enabled() { return Config.get().bool("SONGS_ENABLED", false); }

    public static String status() {
        if (enabled()) return "ACE-Step at " + url();
        if (!installed()) return "not installed (GPU PCs: run setup-songs.ps1)";
        return "installed, but this PC has no suitable GPU (needs 4 GB+ VRAM); set SONGS_ENABLED=true to force";
    }

    static Map<String, String> headers() {
        String key = Config.get().str("ACESTEP_API_KEY", "");
        Map<String, String> h = new HashMap<>();
        if (!key.isEmpty()) h.put("Authorization", "Bearer " + key);
        return h;
    }

    static boolean up() {
        try {
            Http.getJson(url() + "/health", headers());
            return true;
        } catch (RuntimeException e) {
            return e instanceof Http.HttpException;
        }
    }

    /** Starts the bundled ACE-Step API server if it is not running. First start downloads ~10 GB of models. */
    static synchronized void ensureServer() {
        if (up()) return;
        if (!installed()) throw new IllegalStateException("ACE-Step is not running at " + url() + " and is not installed. "
                + "On a PC with an NVIDIA GPU run: powershell -ExecutionPolicy Bypass -File .\\setup-songs.ps1");
        Path log = Config.get().dataDir().resolve("acestep-server.log");
        try {
            Files.createDirectories(log.getParent());
            ProcessBuilder pb = new ProcessBuilder("cmd", "/c", "start_api_server.bat").directory(home().toFile())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
            pb.environment().put("PORT", url().replaceAll(".*:(\\d+)$", "$1"));
            pb.start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        long minutes = (long) Config.get().num("ACESTEP_START_MINUTES", 30);
        Log.info("songs", "Starting ACE-Step server (first start downloads models; log: " + log + ")");
        long deadline = System.currentTimeMillis() + minutes * 60_000;
        while (System.currentTimeMillis() < deadline) {
            sleep(10_000);
            if (up()) {
                Log.info("songs", "ACE-Step server is ready");
                return;
            }
        }
        throw new IllegalStateException("ACE-Step server did not start within " + minutes + " minutes; see " + log);
    }

    /** Generates a song and saves it as WAV. Returns the actual duration in seconds. */
    public static double generate(String style, String lyrics, Lang lang, double seconds, Path wav) {
        if (!enabled()) throw new IllegalStateException("Song generation is off: " + status());
        ensureServer();
        Config c = Config.get();
        ObjectNode req = Json.object()
                .put("prompt", style).put("lyrics", lyrics).put("vocal_language", lang.code())
                .put("audio_duration", Math.round(seconds)).put("thinking", c.bool("ACESTEP_THINKING", true))
                .put("batch_size", 1).put("audio_format", "wav")
                .put("inference_steps", (int) c.num("ACESTEP_STEPS", 8));
        String model = c.str("ACESTEP_MODEL", "");
        if (!model.isEmpty()) req.put("model", model);

        JsonNode submit = Http.postJson(url() + "/release_task", headers(), req, Duration.ofMinutes(2));
        String taskId = submit.path("data").path("task_id").asText("");
        if (taskId.isEmpty()) throw new IllegalStateException("ACE-Step did not accept the task: " + submit);
        Log.info("songs", "ACE-Step task " + taskId + " (" + Math.round(seconds) + "s, " + lang.name() + ")");

        ObjectNode q = Json.object();
        q.putArray("task_id_list").add(taskId);
        long deadline = System.currentTimeMillis() + (long) c.num("ACESTEP_TIMEOUT_MINUTES", 20) * 60_000;
        while (System.currentTimeMillis() < deadline) {
            sleep(5000);
            JsonNode item = first(Http.postJson(url() + "/query_result", headers(), q, Duration.ofMinutes(1)).path("data"));
            int status = item.path("status").asInt(0);
            if (status == 2) throw new IllegalStateException("ACE-Step failed: " + item.path("result").asText(item.toString()));
            if (status != 1) continue;
            String file = resultFile(item);
            Path raw = wav.resolveSibling("song_raw" + extension(file));
            Http.download(file.startsWith("http") ? file : url() + file, raw, headers(), Duration.ofMinutes(5));
            Ffmpeg.run(wav.getParent(), List.of("-i", raw.toString(), "-ar", "48000", "-ac", "2", "-c:a", "pcm_s16le", wav.toString()));
            raw.toFile().delete();
            return Ffmpeg.duration(wav);
        }
        throw new IllegalStateException("ACE-Step timed out on task " + taskId);
    }

    static JsonNode first(JsonNode data) { return data.isArray() ? data.path(0) : data; }

    /** The result field is a JSON string holding a list of generated files. */
    public static String resultFile(JsonNode item) {
        JsonNode result = item.path("result");
        JsonNode parsed = result.isTextual() ? Json.parse(result.asText()) : result;
        String file = first(parsed).path("file").asText("");
        if (file.isEmpty()) throw new IllegalStateException("ACE-Step result has no audio file: " + result);
        return file;
    }

    private static String extension(String file) {
        String f = file.toLowerCase();
        for (String ext : List.of(".wav", ".flac", ".mp3", ".opus", ".aac")) if (f.contains(ext)) return ext;
        return ".wav";
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
