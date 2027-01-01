package com.ytagent.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.ai.Ai;
import com.ytagent.media.Ffmpeg;
import com.ytagent.store.Store;
import com.ytagent.util.Json;
import com.ytagent.util.Log;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Agent 5: automated QA (technical checks + AI quality/policy review). Its verdict is advisory;
 * a human makes the final approve/reject call in the dashboard or CLI.
 */
public final class ApprovalAgent {
    private static final String NAME = "approval";

    private ApprovalAgent() {}

    public static ObjectNode review(Store.Video video) {
        Config.Format f = Config.get().format(video.format());
        ArrayNode checks = Json.array();
        JsonNode script = video.data().path("script");
        Path file = video.file("final.mp4");

        boolean exists = Files.exists(file);
        check(checks, "Video file rendered", exists, exists ? "final.mp4" : "missing");
        if (exists) {
            double d = Ffmpeg.duration(file);
            if (f.isShort()) {
                check(checks, "Shorts length 15-180s", d >= 15 && d <= 180, "%.1fs".formatted(d));
            } else {
                check(checks, "Long-form length >= 4 min", d >= 240, "%.1f min".formatted(d / 60));
            }
            check(checks, "Has audio track", Ffmpeg.hasAudio(file), "");
        }
        String title = script.path("title").asText();
        check(checks, "Title 1-100 chars", !title.isBlank() && title.length() <= 100, title.length() + " chars");
        check(checks, "Description <= 5000 chars", script.path("description").asText().length() <= 5000, "");
        int tagChars = 0;
        for (JsonNode t : script.path("tags")) tagChars += t.asText().length() + 1;
        check(checks, "Tags <= 500 chars total", tagChars <= 500, tagChars + " chars");
        check(checks, "Thumbnail rendered", Files.exists(video.file("thumbnail.jpg")), "");
        boolean technicalOk = true;
        for (JsonNode c : checks) technicalOk &= c.path("pass").asBoolean();

        Log.info(NAME, "Reviewing script and metadata with AI");
        JsonNode ai = Ai.askJson("""
                Review this %s YouTube video before publishing. %s
                Language: %s - judge the %s text as a native speaker (fluency, natural phrasing, correct script).
                Write summary, strengths, issues and revision_feedback in ENGLISH.
                Title: %s
                Description: %s
                Tags: %s
                Thumbnail text: %s
                Scenes (narration + visual): %s
                Rendered length: %s seconds

                Evaluate: hook strength in the first 3 seconds, retention/pacing, clarity, factual risk
                (unsupported claims, made-up numbers), YouTube Community Guidelines and advertiser-friendly
                guidelines, misleading title/thumbnail, copyright or trademark risk, and SEO.
                Score 1-10 (8+ = publish as is). verdict is "approve" when score >= 7 and there are no
                policy flags, otherwise "revise". revision_feedback must be concrete instructions a writer can
                apply directly (empty string when verdict is approve).

                JSON schema:
                {"score":0,"verdict":"approve|revise","summary":"...","strengths":["..."],"issues":["..."],
                 "policy_flags":["..."],"revision_feedback":"...","suggested_title":"..."}
                """.formatted(f.name(),
                        f.isSong() ? "It is an AI-generated original song (ACE-Step) with AI visuals; also judge lyric quality and originality."
                                : f.isStory() ? "It is an original AI-animated dialogue mini-drama with fruit/vegetable-headed characters; "
                                + "judge hook, suspense, cliffhanger, dialogue naturalness and that it stays family-friendly."
                                : "It uses stock footage or AI images + AI voiceover.",
                        VideoGeneratorAgent.lang(video).label(), VideoGeneratorAgent.lang(video).name(),
                        title, script.path("description").asText(), Json.write(script.path("tags")),
                        script.path("thumbnail_text").asText(), Json.write(script.path("scenes")),
                        video.data().path("render").path("duration_s").asText("?")),
                "You are a strict YouTube channel editor and brand-safety reviewer.", false, 1);

        ObjectNode review = Json.object();
        review.set("checks", checks);
        review.put("technical_ok", technicalOk);
        review.setAll((ObjectNode) ai);
        if (!technicalOk) review.put("verdict", "revise");
        video.data().set("review", review);
        video.save();
        Log.info(NAME, "Score %d/10, verdict: %s".formatted(review.path("score").asInt(), review.path("verdict").asText()));
        return review;
    }

    private static void check(ArrayNode checks, String name, boolean pass, String detail) {
        checks.addObject().put("name", name).put("pass", pass).put("detail", detail);
    }
}
