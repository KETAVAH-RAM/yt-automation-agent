package com.ytagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.agents.ApprovalAgent;
import com.ytagent.agents.CompetitorAgent;
import com.ytagent.agents.NicheAgent;
import com.ytagent.agents.VideoEditorAgent;
import com.ytagent.agents.VideoGeneratorAgent;
import com.ytagent.media.Lang;
import com.ytagent.media.SongGen;
import com.ytagent.media.Tts;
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
            case "short", "long", "song", "story" -> List.of(arg);
            default -> throw new IllegalArgumentException("--format must be short, long, both, song or story");
        };
    }

    /** Fails fast (before any AI call) when a format or language cannot be produced on this PC. */
    public static void validate(List<String> fmts, List<Lang> langs) {
        if (fmts.contains("story") && !com.ytagent.media.AiImages.hasToken()) {
            Log.warn(NAME, "Story format without POLLINATIONS_TOKEN: the keyless image model usually draws humans instead "
                    + "of fruit-headed characters. Get a free key at https://enter.pollinations.ai/keys for proper characters.");
        }
        if (fmts.contains("song") && !SongGen.enabled()) {
            throw new IllegalArgumentException("Song videos need ACE-Step: " + SongGen.status());
        }
        for (Lang l : langs) {
            if (!fmts.contains("song") && Tts.engine(l).equals("none")) {
                throw new IllegalArgumentException("No voice for " + l.name() + ": add a free GEMINI_API_KEY to .env");
            }
        }
    }

    public static List<String> run(String niche, String format, int ideasPerFormat) {
        return run(niche, format, ideasPerFormat, null);
    }

    /**
     * Full run. The first language is the original; every other language gets its own adapted video
     * (same idea and visuals, native script and voice). Returns ids of the videos produced.
     */
    public static List<String> run(String niche, String format, int ideasPerFormat, String languages) {
        List<String> fmts = formats(format);
        List<Lang> langs = Lang.parse(languages);
        validate(fmts, langs);
        com.ytagent.media.AiVideo.resetPause();
        Path runDir = Store.newRun(niche);
        Log.info(NAME, "Run " + runDir.getFileName() + " started (" + String.join(", ", langs.stream().map(Lang::name).toList()) + ")");

        ObjectNode run = Store.readRun(runDir);
        run.set("languages", Json.MAPPER.valueToTree(langs.stream().map(Lang::code).toList()));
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
                Store.Video original = Store.Video.create(runDir, f, idea, langs.get(0).code(), null);
                ids.add(original.id());
                produce(original, research, competitors, null);
                if (original.status().equals("failed")) {
                    if (langs.size() > 1) Log.warn(NAME, "Skipping other languages because " + original.id() + " failed");
                    continue;
                }
                for (Lang l : langs.subList(1, langs.size())) {
                    Store.Video version = Store.Video.create(runDir, f, idea, l.code(), original.id());
                    ids.add(version.id());
                    produce(version, research, competitors, null);
                }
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
                JsonNode review;
                try {
                    review = ApprovalAgent.review(video);
                } catch (RuntimeException e) {
                    // The AI review is advisory: a rendered video must not be lost because the reviewer is down.
                    Log.warn(NAME, "AI review failed for " + video.id() + ", sending to human review: " + e.getMessage());
                    synchronized (video) {
                        video.data().putObject("review").put("error", String.valueOf(e.getMessage()))
                                .put("summary", "AI review unavailable: " + e.getMessage());
                    }
                    video.save();
                    break;
                }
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
            try {
                synchronized (video) {
                    video.data().put("error", String.valueOf(e.getMessage()));
                }
                video.setStatus("failed", e.getMessage());
            } catch (RuntimeException saveError) {
                // Never let a save problem abort the rest of the run (other ideas/languages).
                Log.error(NAME, "could not record failure of " + video.id() + ": " + saveError.getMessage());
            }
        }
    }

    static final List<String> IN_FLIGHT = List.of("generating", "rendering", "uploading");

    private static void require(Store.Video video, String action, String... allowed) {
        if (!List.of(allowed).contains(video.status())) {
            throw new IllegalStateException("Cannot " + action + " " + video.id() + " while it is " + video.status());
        }
    }

    /**
     * After a crash/restart nothing is running, so videos left "in flight" would be stuck forever:
     * generating/rendering -> failed (can be revised), uploading -> approved (can retry upload).
     */
    public static void recoverInterrupted() {
        for (Store.Video v : Store.allVideos()) {
            String s = v.status();
            if (s.equals("generating") || s.equals("rendering")) {
                synchronized (v) {
                    v.data().put("error", "Interrupted (app was closed while " + s + "). Use Revise to produce it again.");
                }
                v.setStatus("failed", "interrupted while " + s);
                Log.warn(NAME, "Recovered interrupted video " + v.id() + " (" + s + " -> failed)");
            } else if (s.equals("uploading")) {
                synchronized (v) {
                    v.data().put("upload_error", "Upload was interrupted. Check YouTube Studio before retrying to avoid a duplicate.");
                }
                v.setStatus("approved", "upload interrupted");
                Log.warn(NAME, "Recovered interrupted upload " + v.id() + " (-> approved)");
            }
        }
    }

    /** Marks a revision as queued (dashboard) so the UI shows progress before the job thread picks it up. */
    public static void queueRevision(String videoId) {
        Store.Video video = Store.find(videoId);
        require(video, "revise", "pending_review", "rejected", "failed");
        video.setStatus("generating", "queued revision");
    }

    /** Human-requested revision from the dashboard/CLI. */
    public static void revise(String videoId, String feedback) { revise(videoId, feedback, false); }

    public static void revise(String videoId, String feedback, boolean queued) {
        Store.Video video = Store.find(videoId);
        if (queued) require(video, "revise", "generating");
        else require(video, "revise", "pending_review", "rejected", "failed");
        ObjectNode run = Store.readRun(video.runDir());
        synchronized (video) {
            video.data().remove("error");
            video.data().remove("stale_source");
            // Old title/description/tag edits would silently override the revised script.
            if (video.data().has("meta")) {
                video.data().set("meta_before_revision", video.data().remove("meta"));
            }
        }
        produce(video, run.path("research"), run.path("competitors"), feedback);
        if (video.data().path("source_video").asText("").isEmpty()) markVersionsStale(video);
    }

    /** After an original changes, its language versions still show the old script: flag them for a re-revise. */
    static void markVersionsStale(Store.Video original) {
        for (Store.Video v : Store.allVideos()) {
            if (!original.id().equals(v.snapshot().path("source_video").asText(""))) continue;
            if (IN_FLIGHT.contains(v.status()) || v.status().equals("uploaded")) continue;
            synchronized (v) {
                v.data().put("stale_source", true);
            }
            v.save();
            Log.info(NAME, v.id() + " is out of date because " + original.id() + " was revised");
        }
    }

    public static void approve(String videoId, String privacy) {
        Store.Video video = Store.find(videoId);
        require(video, "approve", "pending_review", "rejected");
        video.setStatus("approved", "approved by human");
        if (Config.get().bool("AUTO_UPLOAD_ON_APPROVE", true)) upload(videoId, privacy);
    }

    public static void reject(String videoId, String reason) {
        Store.Video video = Store.find(videoId);
        require(video, "reject", "pending_review", "approved", "failed");
        video.setStatus("rejected", reason == null ? "" : reason);
    }

    public static void upload(String videoId, String privacy) {
        Store.Video video = Store.find(videoId);
        require(video, "upload", "approved");
        if (!video.data().path("youtube_id").asText("").isEmpty()) {
            throw new IllegalStateException("Already uploaded as " + video.data().path("youtube_url").asText());
        }
        JsonNode meta = metadata(video);
        String priv = privacy == null || privacy.isBlank() ? Config.get().str("UPLOAD_PRIVACY", "private") : privacy;
        video.setStatus("uploading", priv);
        String ytId;
        try {
            List<String> tags = new ArrayList<>();
            meta.path("tags").forEach(t -> tags.add(t.asText()));
            ytId = YouTubeUploader.upload(video.file("final.mp4"), meta.path("title").asText(),
                    meta.path("description").asText(), tags, video.file("thumbnail.jpg"), priv,
                    VideoGeneratorAgent.lang(video).code());
        } catch (Exception e) {
            Log.error("upload", e.getMessage());
            synchronized (video) {
                video.data().put("upload_error", String.valueOf(e.getMessage()));
            }
            video.setStatus("approved", "upload failed: " + e.getMessage());
            return;
        }
        // The video is live now: record its id before anything else can fail, so a retry never duplicates it.
        synchronized (video) {
            video.data().put("youtube_id", ytId).put("youtube_url",
                    (video.format().equals("long") ? "https://youtu.be/" : "https://youtube.com/shorts/") + ytId);
            video.data().remove("upload_error");
        }
        video.setStatus("uploaded", priv);
        Log.info("upload", "Uploaded " + video.id() + " -> " + video.data().path("youtube_url").asText());
    }

    /** Upload metadata: human edits (meta) override the script's values. */
    public static JsonNode metadata(Store.Video video) {
        JsonNode data = video.snapshot();
        JsonNode script = data.path("script");
        ObjectNode meta = Json.object();
        meta.put("title", script.path("title").asText());
        String desc = script.path("description").asText();
        StringBuilder credits = new StringBuilder();
        boolean stock = false;
        for (JsonNode cr : data.path("credits")) {
            String line = cr.asText();
            if (line.startsWith("pexels:") || line.startsWith("pixabay:")) stock = true;
            else credits.append('\n').append(line);
        }
        if (stock) credits.insert(0, "\nStock footage: Pexels / Pixabay (free license).");
        String music = data.path("render").path("music_credit").asText("");
        if (!music.isEmpty()) credits.append('\n').append(music);
        if (credits.length() > 0) desc += "\n\nCredits:" + credits;
        meta.put("description", desc);
        meta.set("tags", script.path("tags"));
        JsonNode edits = data.path("meta");
        if (edits.isObject()) meta.setAll((ObjectNode) edits);
        return meta;
    }
}
