package com.ytagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.agents.ApprovalAgent;
import com.ytagent.agents.CompetitorAgent;
import com.ytagent.agents.NicheAgent;
import com.ytagent.agents.VideoEditorAgent;
import com.ytagent.agents.VideoGeneratorAgent;
import com.ytagent.store.Store;
import com.ytagent.util.Json;
import com.ytagent.util.Log;
import com.ytagent.youtube.YouTubeUploader;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Orchestrates the 5 agents: niche -> competitor -> generator -> editor -> approval (-> upload). */
public final class Pipeline {
    private static final String NAME = "pipeline";

    private Pipeline() {}

    public static List<String> formats(String arg) {
        return switch (arg) {
            case "both" -> List.of("short", "long");
            case "short", "long" -> List.of(arg);
            default -> throw new IllegalArgumentException("--format must be short, long or both");
        };
    }

    /** Full run. Returns ids of the videos produced (each ends in pending_review or failed). */
    public static List<String> run(String niche, String format, int ideasPerFormat) {
        List<String> fmts = formats(format);
        Path runDir = Store.newRun(niche);
        Log.info(NAME, "Run " + runDir.getFileName() + " started");

        ObjectNode run = Store.readRun(runDir);
        JsonNode research = NicheAgent.run(niche, fmts);
        run.set("research", research);
        Store.writeRun(runDir, run);

        int ideaCount = ideasPerFormat * fmts.size();
        JsonNode competitors = CompetitorAgent.run(research, ideaCount);
        run.set("competitors", competitors);
        Store.writeRun(runDir, run);

        List<String> ids = new ArrayList<>();
        for (String f : fmts) {
            for (JsonNode idea : CompetitorAgent.ideasFor(competitors, f, ideasPerFormat)) {
                Store.Video video = Store.Video.create(runDir, f, idea);
                ids.add(video.id());
                produce(video, research, competitors, null);
            }
        }
        Log.info(NAME, "Run finished: " + ids.size() + " video(s) ready for review in the dashboard");
        return ids;
    }

    /** Generate -> edit -> review, with an optional automatic revision when the AI review scores it low. */
    public static void produce(Store.Video video, JsonNode research, JsonNode competitors, String feedback) {
        Config c = Config.get();
        int threshold = (int) c.num("AUTO_REVISE_BELOW", 6);
        int maxRevisions = (int) c.num("MAX_AUTO_REVISIONS", 1);
        try {
            String fb = feedback;
            for (int attempt = 0; ; attempt++) {
                video.setStatus("generating", fb == null ? "" : "revision: " + fb);
                VideoGeneratorAgent.run(video, research, competitors, fb);
                video.setStatus("rendering", "");
                VideoEditorAgent.run(video);
                JsonNode review = ApprovalAgent.review(video);
                boolean low = review.path("score").asInt() < threshold || !review.path("technical_ok").asBoolean(true);
                String nextFeedback = review.path("revision_feedback").asText("");
                if (low && attempt < maxRevisions && !nextFeedback.isBlank()) {
                    Log.info(NAME, "Score below " + threshold + ", auto-revising " + video.id());
                    fb = nextFeedback;
                    continue;
                }
                break;
            }
            video.setStatus("pending_review", "awaiting human approval");
        } catch (RuntimeException e) {
            Log.error(NAME, video.id() + " failed: " + e.getMessage());
            video.data().put("error", e.getMessage());
            video.setStatus("failed", e.getMessage());
        }
    }

    /** Human-requested revision from the dashboard/CLI. */
    public static void revise(String videoId, String feedback) {
        Store.Video video = Store.find(videoId);
        ObjectNode run = Store.readRun(video.runDir());
        video.data().remove("error");
        produce(video, run.path("research"), run.path("competitors"), feedback);
    }

    public static void approve(String videoId, String privacy) {
        Store.Video video = Store.find(videoId);
        video.setStatus("approved", "approved by human");
        if (Config.get().bool("AUTO_UPLOAD_ON_APPROVE", true)) upload(videoId, privacy);
    }

    public static void reject(String videoId, String reason) {
        Store.find(videoId).setStatus("rejected", reason == null ? "" : reason);
    }

    public static void upload(String videoId, String privacy) {
        Store.Video video = Store.find(videoId);
        if (!List.of("approved", "uploading").contains(video.status())) {
            throw new IllegalStateException("Only approved videos can be uploaded (status: " + video.status() + ")");
        }
        JsonNode meta = metadata(video);
        String priv = privacy == null || privacy.isBlank() ? Config.get().str("UPLOAD_PRIVACY", "private") : privacy;
        video.setStatus("uploading", priv);
        try {
            List<String> tags = new ArrayList<>();
            meta.path("tags").forEach(t -> tags.add(t.asText()));
            String ytId = YouTubeUploader.upload(video.file("final.mp4"), meta.path("title").asText(),
                    meta.path("description").asText(), tags, video.file("thumbnail.jpg"), priv);
            video.data().put("youtube_id", ytId).put("youtube_url",
                    (video.format().equals("short") ? "https://youtube.com/shorts/" : "https://youtu.be/") + ytId);
            video.data().remove("upload_error");
            video.setStatus("uploaded", priv);
            Log.info("upload", "Uploaded " + video.id() + " -> " + video.data().path("youtube_url").asText());
        } catch (Exception e) {
            Log.error("upload", e.getMessage());
            video.data().put("upload_error", String.valueOf(e.getMessage()));
            video.setStatus("approved", "upload failed: " + e.getMessage());
        }
    }

    /** Upload metadata: human edits (meta) override the script's values. */
    public static JsonNode metadata(Store.Video video) {
        JsonNode script = video.data().path("script");
        ObjectNode meta = Json.object();
        meta.put("title", script.path("title").asText());
        String desc = script.path("description").asText();
        StringBuilder credits = new StringBuilder();
        boolean stock = false;
        for (JsonNode cr : video.data().path("credits")) {
            String line = cr.asText();
            if (line.startsWith("pexels:") || line.startsWith("pixabay:")) stock = true;
            else credits.append('\n').append(line);
        }
        if (stock) credits.insert(0, "\nStock footage: Pexels / Pixabay (free license).");
        String music = video.data().path("render").path("music_credit").asText("");
        if (!music.isEmpty()) credits.append('\n').append(music);
        if (credits.length() > 0) desc += "\n\nCredits:" + credits;
        meta.put("description", desc);
        meta.set("tags", script.path("tags"));
        JsonNode edits = video.data().path("meta");
        if (edits.isObject()) meta.setAll((ObjectNode) edits);
        return meta;
    }
}
