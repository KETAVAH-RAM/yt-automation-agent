package com.ytagent.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.util.Json;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** File-based state: data/runs/&lt;run&gt;/run.json and data/runs/&lt;run&gt;/videos/&lt;video&gt;/video.json. */
public final class Store {
    public static final Set<String> STATUSES = Set.of("generating", "rendering", "pending_review", "approved",
            "rejected", "uploading", "uploaded", "failed");

    private Store() {}

    public static String newId(String prefix) {
        return prefix + "-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    public static Path runsDir() {
        Path p = Config.get().dataDir().resolve("runs");
        try {
            Files.createDirectories(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return p;
    }

    public static Path newRun(String niche) {
        Path dir = runsDir().resolve(newId("run"));
        ObjectNode run = Json.object().put("id", dir.getFileName().toString()).put("niche", niche)
                .put("created_at", Instant.now().toString());
        Json.write(dir.resolve("run.json"), run);
        return dir;
    }

    public static ObjectNode readRun(Path runDir) {
        return (ObjectNode) Json.read(runDir.resolve("run.json"));
    }

    public static void writeRun(Path runDir, JsonNode run) {
        Json.write(runDir.resolve("run.json"), run);
    }

    public static List<Video> allVideos() {
        try (Stream<Path> s = Files.walk(runsDir(), 4)) {
            return s.filter(p -> p.getFileName().toString().equals("video.json"))
                    .map(p -> new Video(p.getParent()))
                    .sorted(Comparator.comparing((Video v) -> v.data().path("created_at").asText()).reversed())
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static Video find(String videoId) {
        if (!videoId.matches("[A-Za-z0-9-]+")) throw new IllegalArgumentException("Bad video id");
        return allVideos().stream().filter(v -> v.id().equals(videoId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Video not found: " + videoId));
    }

    public static final class Video {
        private final Path folder;
        private ObjectNode data;

        public Video(Path folder) {
            this.folder = folder;
            Path f = folder.resolve("video.json");
            this.data = Files.exists(f) ? (ObjectNode) Json.read(f) : Json.object();
        }

        public static Video create(Path runDir, String format, JsonNode idea) {
            String id = newId(format);
            Video v = new Video(runDir.resolve("videos").resolve(id));
            v.data.put("id", id).put("run_id", runDir.getFileName().toString()).put("format", format)
                    .put("status", "generating").put("created_at", Instant.now().toString());
            v.data.set("idea", idea);
            v.data.putArray("history");
            v.save();
            return v;
        }

        public String id() { return data.path("id").asText(); }

        public String format() { return data.path("format").asText(); }

        public String status() { return data.path("status").asText(); }

        public ObjectNode data() { return data; }

        public Path folder() { return folder; }

        public Path file(String name) { return folder.resolve(name); }

        public Path runDir() { return folder.getParent().getParent(); }

        public synchronized void reload() { data = (ObjectNode) Json.read(folder.resolve("video.json")); }

        public synchronized void save() {
            data.put("updated_at", Instant.now().toString());
            Json.write(folder.resolve("video.json"), data);
        }

        public synchronized void setStatus(String status, String note) {
            if (!STATUSES.contains(status)) throw new IllegalArgumentException(status);
            data.put("status", status);
            ObjectNode h = data.withArray("history").addObject();
            h.put("at", Instant.now().toString()).put("status", status).put("note", note == null ? "" : note);
            save();
        }
    }
}
