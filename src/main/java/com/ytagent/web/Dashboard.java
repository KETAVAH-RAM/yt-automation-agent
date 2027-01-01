package com.ytagent.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.ytagent.Config;
import com.ytagent.Pipeline;
import com.ytagent.ai.Ai;
import com.ytagent.media.Lang;
import com.ytagent.media.SongGen;
import com.ytagent.media.Tts;
import com.ytagent.store.Store;
import com.ytagent.util.Json;
import com.ytagent.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Local approval dashboard (http://localhost:8787). Binds to 127.0.0.1 only. */
public final class Dashboard {
    private static final Pattern VIDEO_ACTION = Pattern.compile("^/api/videos/([A-Za-z0-9-]+)(?:/(\\w+))?$");
    private static final Pattern MEDIA = Pattern.compile("^/media/([A-Za-z0-9-]+)/(final\\.mp4|thumbnail\\.jpg)$");
    private static final Set<String> PRIVACY = Set.of("private", "unlisted", "public");

    // Heavy work (AI + rendering) runs one job at a time; uploads have their own lane.
    private final ExecutorService jobs = Executors.newSingleThreadExecutor();
    private final ExecutorService uploads = Executors.newSingleThreadExecutor();
    private final AtomicInteger queued = new AtomicInteger();
    private volatile String current = "";

    public void start(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        this.port = port;
        Pipeline.recoverInterrupted();
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.createContext("/", this::handle);
        server.start();
        Log.info("dashboard", "Open http://localhost:" + port);
    }

    private int port;

    /**
     * Blocks other websites from driving the local dashboard: the Host header must be localhost (defeats DNS
     * rebinding), a cross-site Origin is rejected, and POSTs must be JSON (forces a CORS preflight we never allow).
     */
    private String blockedReason(HttpExchange ex) {
        String host = String.valueOf(ex.getRequestHeaders().getFirst("Host")).toLowerCase(java.util.Locale.ROOT);
        Set<String> okHosts = Set.of("localhost:" + port, "127.0.0.1:" + port, "[::1]:" + port);
        if (!okHosts.contains(host)) return "bad host";
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin != null && !origin.equals("http://" + host) && !origin.equals("null")) return "cross-site request";
        if (ex.getRequestMethod().equals("POST")) {
            String ct = String.valueOf(ex.getRequestHeaders().getFirst("Content-Type")).toLowerCase(java.util.Locale.ROOT);
            if (!ct.startsWith("application/json")) return "POST must be application/json";
        }
        return null;
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String blocked = blockedReason(ex);
            if (blocked != null) {
                json(ex, 403, Json.object().put("error", "Forbidden: " + blocked));
                return;
            }
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            if (path.equals("/") || path.equals("/index.html")) {
                try (InputStream in = Dashboard.class.getResourceAsStream("/web/index.html")) {
                    send(ex, 200, "text/html; charset=utf-8", in.readAllBytes());
                }
                return;
            }
            Matcher media = MEDIA.matcher(path);
            if (media.matches() && method.equals("GET")) {
                serveFile(ex, Store.find(media.group(1)).file(media.group(2)));
                return;
            }
            if (path.equals("/api/status") && method.equals("GET")) {
                ObjectNode s = Json.object().put("current", current).put("queued", queued.get()).put("ai", aiSummary())
                        .put("hw", com.ytagent.Hardware.summary()).put("tier", com.ytagent.Hardware.tier());
                s.set("profile", Json.MAPPER.valueToTree(com.ytagent.Hardware.profile()));
                if (com.ytagent.Hardware.specs() != null) s.set("specs", Json.MAPPER.valueToTree(com.ytagent.Hardware.specs()));
                ArrayNode chain = s.putArray("providers");
                try {
                    for (String p : Ai.chain()) chain.addObject().put("name", p).put("label", Ai.describe(p)).put("configured", Ai.configured(p));
                } catch (RuntimeException ignored) {
                    // invalid AI_PROVIDER is reported via "ai"
                }
                ArrayNode langs = s.putArray("languages");
                List<String> defaults = Lang.parse(null).stream().map(Lang::code).toList();
                for (Lang l : Lang.all()) {
                    String engine = Tts.engine(l);
                    langs.addObject().put("code", l.code()).put("name", l.name()).put("native", l.nativeName())
                            .put("voice", Tts.describe(l)).put("ready", !engine.equals("none"))
                            .put("default", defaults.contains(l.code()));
                }
                s.put("songs", SongGen.enabled()).put("songs_status", SongGen.status());
                ArrayNode log = s.putArray("log");
                List<String> recent = Log.recent();
                recent.subList(Math.max(0, recent.size() - 80), recent.size()).forEach(log::add);
                json(ex, 200, s);
                return;
            }
            if (path.equals("/api/videos") && method.equals("GET")) {
                ArrayNode list = Json.array();
                for (Store.Video v : Store.allVideos()) {
                    JsonNode d = v.snapshot();
                    list.addObject().put("id", v.id()).put("format", v.format()).put("status", v.status())
                            .put("language", d.path("language").asText("en"))
                            .put("group", d.path("group").asText(v.id()))
                            .put("title", Pipeline.metadata(v).path("title").asText(d.path("idea").path("title").asText()))
                            .put("score", d.path("review").path("score").asInt(0))
                            .put("verdict", d.path("review").path("verdict").asText(""))
                            .put("created_at", d.path("created_at").asText())
                            .put("updated_at", d.path("updated_at").asText())
                            .put("duration_s", d.path("render").path("duration_s").asDouble(0))
                            .put("has_thumb", Files.exists(v.file("thumbnail.jpg")))
                            .put("youtube_url", d.path("youtube_url").asText(""))
                            .put("has_video", Files.exists(v.file("final.mp4")));
                }
                json(ex, 200, list);
                return;
            }
            if (path.equals("/api/runs") && method.equals("POST")) {
                JsonNode body = body(ex);
                String niche = body.path("niche").asText("").strip();
                String format = body.path("format").asText("short");
                int ideas = Math.max(1, Math.min(5, body.path("ideas").asInt(1)));
                String languages = body.path("languages").asText("").strip();
                List<Lang> langs = Lang.parse(languages);
                Pipeline.validate(Pipeline.formats(format), langs);
                submit("Run: " + (niche.isEmpty() ? "auto-discover" : niche) + " [" + format + ", "
                                + String.join("/", langs.stream().map(Lang::code).toList()) + "]",
                        () -> Pipeline.run(niche, format, ideas, languages));
                json(ex, 202, Json.object().put("queued", true));
                return;
            }
            Matcher m = VIDEO_ACTION.matcher(path);
            if (m.matches()) {
                Store.Video video = Store.find(m.group(1));
                String action = m.group(2);
                if (action == null && method.equals("GET")) {
                    ObjectNode d = video.snapshot();
                    d.set("upload_meta", Pipeline.metadata(video));
                    JsonNode run = Store.readRun(video.runDir());
                    d.set("run", Json.object().put("niche", run.path("niche").asText())
                            .<ObjectNode>set("chosen", run.path("research").path("chosen"))
                            .<ObjectNode>set("ranking", run.path("research").path("ranking"))
                            .<ObjectNode>set("content_gaps", run.path("competitors").path("content_gaps"))
                            .set("competitors", run.path("competitors").path("competitors")));
                    json(ex, 200, d);
                    return;
                }
                if (method.equals("POST") && action != null) {
                    JsonNode body = body(ex);
                    switch (action) {
                        case "approve" -> {
                            requireStatus(video, "pending_review", "rejected");
                            String privacy = privacy(body);
                            video.setStatus("approved", "approved by human");
                            if (Config.get().bool("AUTO_UPLOAD_ON_APPROVE", true)) {
                                uploads.submit(() -> safe(() -> Pipeline.upload(video.id(), privacy)));
                            }
                        }
                        case "upload" -> {
                            requireStatus(video, "approved");
                            String privacy = privacy(body);
                            uploads.submit(() -> safe(() -> Pipeline.upload(video.id(), privacy)));
                        }
                        case "reject" -> Pipeline.reject(video.id(), body.path("reason").asText(""));
                        case "revise" -> {
                            String fb = body.path("feedback").asText("").strip();
                            if (fb.isEmpty()) throw new IllegalArgumentException("Feedback is required");
                            Pipeline.queueRevision(video.id());
                            submit("Revise " + video.id(), () -> Pipeline.revise(video.id(), fb, true));
                        }
                        case "meta" -> {
                            requireStatus(video, "pending_review", "rejected", "approved", "failed");
                            synchronized (video) {
                                ObjectNode meta = video.data().putObject("meta");
                                meta.put("title", body.path("title").asText());
                                meta.put("description", body.path("description").asText());
                                ArrayNode tags = meta.putArray("tags");
                                for (String t : body.path("tags").asText("").split(",")) if (!t.isBlank()) tags.add(t.strip());
                            }
                            video.save();
                        }
                        default -> throw new IllegalArgumentException("Unknown action " + action);
                    }
                    json(ex, 200, Json.object().put("ok", true));
                    return;
                }
            }
            json(ex, 404, Json.object().put("error", "not found"));
        } catch (IllegalArgumentException | IllegalStateException e) {
            json(ex, 400, Json.object().put("error", e.getMessage()));
        } catch (Exception e) {
            json(ex, 500, Json.object().put("error", String.valueOf(e.getMessage())));
        } finally {
            ex.close();
        }
    }

    private static String aiSummary() {
        try {
            return Ai.summary();
        } catch (RuntimeException e) {
            return e.getMessage();
        }
    }

    private static String privacy(JsonNode body) {
        String p = body.path("privacy").asText("");
        if (!p.isEmpty() && !PRIVACY.contains(p)) throw new IllegalArgumentException("privacy must be private|unlisted|public");
        return p;
    }

    private static void requireStatus(Store.Video v, String... allowed) {
        if (!List.of(allowed).contains(v.status())) {
            throw new IllegalStateException("Not allowed while status is " + v.status());
        }
    }

    private void submit(String label, Runnable task) {
        queued.incrementAndGet();
        jobs.submit(() -> {
            queued.decrementAndGet();
            current = label + " (started " + Instant.now().toString().substring(11, 19) + " UTC)";
            try {
                safe(task);
            } finally {
                current = "";
            }
        });
    }

    private static void safe(Runnable r) {
        try {
            r.run();
        } catch (Exception e) {
            Log.error("job", String.valueOf(e.getMessage()));
        }
    }

    private static JsonNode body(HttpExchange ex) throws IOException {
        byte[] b = ex.getRequestBody().readAllBytes();
        return b.length == 0 ? Json.object() : Json.parse(new String(b, StandardCharsets.UTF_8));
    }

    private static void json(HttpExchange ex, int status, Object body) throws IOException {
        send(ex, status, "application/json; charset=utf-8", Json.write(body).getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange ex, int status, String type, byte[] bytes) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    /** Streams a file with HTTP Range support so the browser can seek inside videos. */
    private static void serveFile(HttpExchange ex, Path file) throws IOException {
        if (!Files.exists(file)) {
            json(ex, 404, Json.object().put("error", "file not ready"));
            return;
        }
        long size = Files.size(file);
        long start = 0, end = size - 1;
        String range = ex.getRequestHeaders().getFirst("Range");
        int status = 200;
        if (range != null && range.startsWith("bytes=")) {
            String[] parts = range.substring(6).split("-", 2);
            if (!parts[0].isEmpty()) start = Long.parseLong(parts[0]);
            if (parts.length > 1 && !parts[1].isEmpty()) end = Math.min(Long.parseLong(parts[1]), size - 1);
            if (parts[0].isEmpty() && parts.length > 1) { start = Math.max(0, size - Long.parseLong(parts[1])); end = size - 1; }
            status = 206;
            ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + size);
        }
        long len = end - start + 1;
        ex.getResponseHeaders().set("Content-Type", file.toString().endsWith(".mp4") ? "video/mp4" : "image/jpeg");
        ex.getResponseHeaders().set("Accept-Ranges", "bytes");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, len);
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r"); OutputStream os = ex.getResponseBody()) {
            raf.seek(start);
            byte[] buf = new byte[64 * 1024];
            long left = len;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                os.write(buf, 0, n);
                left -= n;
            }
        } catch (IOException ignored) {
            // browser cancelled the range request while seeking
        }
    }
}
