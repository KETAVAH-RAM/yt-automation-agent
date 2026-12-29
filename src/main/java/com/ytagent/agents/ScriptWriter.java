package com.ytagent.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.ai.Ai;
import com.ytagent.util.Json;
import com.ytagent.util.Log;

import java.util.List;
import java.util.Set;

/**
 * Multi-pass script writer: (1) plan = hook variants + beat outline, (2) draft, (3) retention-editor rewrite.
 * SCRIPT_PASSES=1 skips planning and editing (fastest on slow local models).
 */
final class ScriptWriter {
    private static final String NAME = "writer";
    static final Set<String> CAMERAS = Set.of("push_in", "pull_out", "pan_left", "pan_right", "pan_up",
            "crash_zoom", "handheld", "drift");

    private static final String CRAFT = """
            Retention craft rules (follow all):
            - Hook in the first 3 seconds: open a curiosity loop, a bold claim you can back up, or a surprising
              specific. Never start with greetings, "in this video", or the channel name.
            - One idea per scene. Short sentences (max ~14 words). Second person ("you"). Concrete nouns and numbers
              only when true; no invented statistics.
            - Every 2-3 scenes add a pattern interrupt: a question, a twist ("But here's the catch"), a quick list,
              or a contrast.
            - Keep open loops: tease what's coming ("the third one surprised me") and pay them off.
            - Payoff before the end; no filler outro. Shorts: last line flows back into the first line (loop).
            """;

    private static final String FIELDS = """
            Field rules:
            - narration: exactly what the voice says. No stage directions, emojis, markdown or URLs.
            - visual_query: 2-4 concrete words for FREE stock footage (e.g. "city traffic night"). No brands or real people.
            - image_prompt: vivid 15-30 word description of ONE striking image (subject, setting, mood, camera angle,
              lighting) for an AI image generator. No text, logos or real people. Same visual style across scenes.
            - camera: one of push_in, pull_out, pan_left, pan_right, pan_up, crash_zoom, handheld, drift.
              Use crash_zoom for the hook and big reveals, handheld for tension, push_in for emphasis.
            - on_screen_text: max 5 punchy words or "" (use on the hook, list items and key reveals).
            - title: max 70 chars, curiosity + clear benefit, no clickbait lies.%s
            - description: 2 short paragraphs + 3-5 hashtags. tags: 10-15 search phrases. thumbnail_text: 2-5 words.
            - music_mood: 2-4 words describing background music (e.g. "upbeat lofi", "dark cinematic tension").
            """;

    private static final String SCHEMA = """
            JSON schema:
            {"title":"...","description":"...","tags":["..."],"thumbnail_text":"...","music_mood":"...",
             "scenes":[{"narration":"...","visual_query":"...","image_prompt":"...","camera":"push_in","on_screen_text":"..."}]}
            """;

    private ScriptWriter() {}

    static JsonNode write(JsonNode idea, Config.Format f, JsonNode research, JsonNode competitors,
                          String feedback, JsonNode previous) {
        int passes = (int) Math.max(1, Math.min(3, Config.get().num("SCRIPT_PASSES", 3)));
        String system = "You are an elite YouTube scriptwriter known for honest, retention-optimised scripts.";
        String context = """
                Niche: %s | Audience: %s
                Idea: %s
                Proven hook patterns in this niche: %s
                Title patterns that work: %s
                Content gaps competitors miss: %s
                """.formatted(
                research.path("chosen").path("sub_niche").asText(),
                research.path("chosen").path("audience").asText("general"),
                Json.write(idea),
                Json.write(competitors.path("hook_patterns")),
                Json.write(competitors.path("title_patterns")),
                Json.write(competitors.path("content_gaps")));
        String length = f.isShort()
                ? """
                  Format: YouTube SHORT (vertical 9:16). Total narration 110-140 words (about 45-55 seconds).
                  6-10 scenes; each scene is ONE sentence of 6-16 words (a 3-5 second visual beat)."""
                : """
                  Format: LONG-FORM (16:9). Total narration 850-1300 words (about 6-9 minutes).
                  25-45 scenes of 1-3 sentences (5-12 second beats). Structure: hook with a clear promise in the
                  first 15 seconds, quick context, 3-6 signposted sections, recap, short subscribe CTA.""";
        String fields = FIELDS.formatted(f.isShort() ? " End the title with #Shorts." : "");
        String revision = feedback == null || feedback.isBlank() ? "" : """

                REVISION REQUEST - fix all of this feedback:
                %s
                Previous script:
                %s
                """.formatted(feedback, Json.write(previous));

        String plan = "";
        if (passes >= 2) {
            Log.info(NAME, "Pass 1/" + passes + ": hook variants + outline");
            JsonNode p = Ai.askJson("""
                    %s
                    %s
                    %s%s
                    Plan the video before writing it:
                    1. Write 5 different hooks (types: curiosity gap, bold claim, shocking specific, question,
                       story-in-media-res). Score each 1-10 for scroll-stopping power and honesty. Pick the best.
                    2. Outline the beats (one line each) with where the open loops, pattern interrupts and payoff go.

                    JSON schema:
                    {"hooks":[{"type":"...","text":"...","score":0}],"best_hook":"...",
                     "outline":["..."],"payoff":"...","angle":"..."}
                    """.formatted(context, length, CRAFT, revision), system, false, 1);
            plan = "\nUse this approved plan (keep the best hook verbatim as scene 1):\n" + Json.write(p) + "\n";
        }

        Log.info(NAME, "Pass " + (passes >= 2 ? 2 : 1) + "/" + passes + ": drafting script");
        JsonNode draft = Ai.askJson("""
                Write the full YouTube video script.
                %s
                %s
                %s
                %s%s%s
                %s
                """.formatted(context, length, CRAFT, fields, plan, revision, SCHEMA), system, false, 1);
        validate(draft);

        if (passes >= 3) {
            Log.info(NAME, "Pass 3/3: retention editor rewrite");
            try {
                JsonNode edited = Ai.askJson("""
                        You are the channel's retention editor. Improve this script, then return the COMPLETE
                        improved script in the same JSON schema.
                        Check: is the hook scroll-stopping in under 3 seconds? Any boring, vague or repeated line?
                        Any sentence over 16 words? Any unsupported claim (remove it)? Are pattern interrupts and
                        payoff present? Is camera/on_screen_text varied and purposeful? Are image prompts vivid
                        and consistent in style?
                        %s
                        %s
                        %s
                        Script to edit:
                        %s
                        %s
                        """.formatted(length, CRAFT, fields, Json.write(draft), SCHEMA),
                        "You are a ruthless but honest YouTube retention editor.", false, 1);
                validate(edited);
                draft = edited;
            } catch (RuntimeException e) {
                Log.warn(NAME, "editor pass failed, keeping draft: " + e.getMessage());
            }
        }
        normalize((ObjectNode) draft);
        return draft;
    }

    private static void validate(JsonNode script) {
        if (!script.path("scenes").isArray() || script.path("scenes").isEmpty()) {
            throw new IllegalStateException("The AI returned a script without scenes");
        }
    }

    /** Fills missing fields so weaker models never break the pipeline. */
    static void normalize(ObjectNode script) {
        List<String> order = List.of("push_in", "pan_right", "pull_out", "pan_up", "drift", "pan_left");
        int i = 0;
        for (JsonNode s : script.withArray("scenes")) {
            ObjectNode scene = (ObjectNode) s;
            String cam = scene.path("camera").asText("");
            if (!CAMERAS.contains(cam)) scene.put("camera", i == 0 ? "crash_zoom" : order.get(i % order.size()));
            if (scene.path("on_screen_text").isMissingNode() || scene.path("on_screen_text").isNull()) scene.put("on_screen_text", "");
            if (scene.path("visual_query").asText("").isBlank()) {
                String n = scene.path("narration").asText("");
                scene.put("visual_query", String.join(" ", List.of(n.split("\\s+")).subList(0, Math.min(3, n.split("\\s+").length))));
            }
            i++;
        }
        if (script.path("music_mood").asText("").isBlank()) script.put("music_mood", "upbeat background");
    }
}
