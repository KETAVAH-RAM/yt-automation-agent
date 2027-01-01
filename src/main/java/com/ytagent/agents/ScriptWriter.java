package com.ytagent.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.ai.Ai;
import com.ytagent.media.Lang;
import com.ytagent.util.Json;
import com.ytagent.util.Log;

import java.util.List;
import java.util.Set;

/**
 * Multi-pass script writer: (1) plan = hook variants + beat outline, (2) draft, (3) retention-editor rewrite.
 * SCRIPT_PASSES=1 skips planning and editing (fastest on slow local models).
 */
public final class ScriptWriter {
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
        return write(idea, f, research, competitors, feedback, previous, Lang.of("en"));
    }

    /** Language rules shared by every pass, so viewer-facing text is native while visual fields stay English. */
    static String languageRules(Lang lang) {
        if (lang.code().equals("en")) return "";
        return """

                LANGUAGE: write narration, on_screen_text, title, description, tags and thumbnail_text in %s,
                using the native %s script (%s). Sound like a popular native %s YouTuber: natural spoken style,
                common English words are fine where locals use them. Write numbers as words so they are read aloud
                correctly. Tags: mix native-script and romanized/English search phrases.
                Keep visual_query, image_prompt, camera and music_mood in ENGLISH (they drive English-only tools).
                """.formatted(lang.name(), lang.name(), lang.nativeName(), lang.name());
    }

    static JsonNode write(JsonNode idea, Config.Format f, JsonNode research, JsonNode competitors,
                          String feedback, JsonNode previous, Lang lang) {
        if (f.isSong()) return writeSong(idea, research, feedback, previous, lang);
        if (f.isStory()) return writeStory(idea, research, feedback, previous, lang);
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
        String fields = FIELDS.formatted(f.isShort() ? " End the title with #Shorts." : "") + languageRules(lang);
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

    /**
     * Adapts a finished script (or song) into another language for native viewers. Scene count and all
     * visual fields are kept from the source, so the same images/footage are reused across languages.
     */
    static JsonNode adapt(JsonNode source, Config.Format f, Lang target, String feedback) {
        int n = source.path("scenes").size();
        String what = f.isSong()
                ? """
                  This is a SONG. Rewrite the lyrics natively in %s so they are singable and rhyme in %s - keep the
                  meaning, mood and the same sections, but do NOT translate word for word. Similar line counts per section.
                  Also adapt "style" only by replacing the vocal language (keep genre, instruments, tempo).""".formatted(target.name(), target.name())
                : f.isStory()
                ? """
                  This is a dialogue mini-drama. Rewrite every spoken line naturally in %s as native speakers would say it
                  (same speaker, same emotion, similar length). Keep character names unchanged.""".formatted(target.name())
                : """
                  This is a narrated YouTube video. Adapt (do not translate literally) for native %s viewers: same facts,
                  same hook strength and pacing, natural spoken %s; keep sentences short.""".formatted(target.name(), target.name());
        String revision = feedback == null || feedback.isBlank() ? "" : "\nAlso apply this reviewer feedback:\n" + feedback + "\n";
        String prompt = """
                %s
                Return the COMPLETE script in the same JSON structure with EXACTLY %d scenes in the same order.
                %s%s
                Source script:
                %s
                """.formatted(what, n, languageRules(target), revision, Json.write(source));
        JsonNode out = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            out = Ai.askJson(prompt, "You are a native " + target.name() + " YouTube writer and localization expert.", false, 1);
            if (out.path("scenes").size() == n) break;
            Log.warn(NAME, target.name() + " version had " + out.path("scenes").size() + " scenes instead of " + n + ", retrying");
            prompt += "\nIMPORTANT: you returned the wrong number of scenes. Return exactly " + n + ".";
        }
        if (out == null || out.path("scenes").size() != n) {
            throw new IllegalStateException("The AI could not keep the scene structure for " + target.name());
        }
        ObjectNode result = (ObjectNode) out;
        for (String keep : List.of("music_mood", "style")) {
            if (source.has(keep) && !keep.equals("style")) result.set(keep, source.get(keep));
        }
        if (!result.has("style") && source.has("style")) result.set("style", source.get("style"));
        for (int i = 0; i < n; i++) {
            ObjectNode dst = (ObjectNode) result.withArray("scenes").get(i);
            JsonNode src = source.path("scenes").get(i);
            for (String keep : List.of("visual_query", "image_prompt", "camera", "section", "speaker", "characters", "emotion")) {
                if (src.has(keep)) dst.set(keep, src.get(keep));
            }
        }
        if (source.has("characters")) result.set("characters", source.get("characters"));
        normalize(result);
        return result;
    }

    /** Writes an original short song: style tags for ACE-Step plus lyrics split into visual sections. */
    static JsonNode writeSong(JsonNode idea, JsonNode research, String feedback, JsonNode previous, Lang lang) {
        double seconds = Config.get().num("SONG_SECONDS", 55);
        String revision = feedback == null || feedback.isBlank() ? "" : """

                REVISION REQUEST - fix all of this feedback:
                %s
                Previous version:
                %s
                """.formatted(feedback, Json.write(previous));
        Log.info(NAME, "Writing " + lang.name() + " song: " + idea.path("title").asText());
        JsonNode song = Ai.askJson("""
                Write an ORIGINAL catchy song for a YouTube Short (about %d seconds) in %s (native %s script).
                Niche: %s | Audience: %s
                Idea: %s

                Rules:
                - 3-5 sections (e.g. Verse, Chorus, Verse 2, Chorus, Outro); the chorus is the hook and repeats.
                - Each section has 2-4 short, singable, rhyming lines (4-9 words each). Total 10-16 lines.
                - Completely original lyrics. Never copy or imitate existing songs or artists.
                - style: comma-separated ACE-Step tags in ENGLISH: genre, mood, instruments, vocal type, tempo,
                  e.g. "telugu folk pop, upbeat, dholak, flute, energetic male vocals, 110 bpm".
                - Each section (= one scene) has: section (name), narration (the lyric lines joined by \\n),
                  on_screen_text (max 4 words or ""), camera, image_prompt and visual_query in ENGLISH.
                - title (max 70 chars, end with #Shorts), description (2 short paragraphs + hashtags), tags,
                  thumbnail_text in %s.%s

                JSON schema:
                {"title":"...","description":"...","tags":["..."],"thumbnail_text":"...","style":"...",
                 "music_mood":"...","scenes":[{"section":"Chorus","narration":"line\\nline","on_screen_text":"",
                 "camera":"push_in","image_prompt":"...","visual_query":"..."}]}
                """.formatted(Math.round(seconds), lang.name(), lang.nativeName(),
                        research.path("chosen").path("sub_niche").asText(),
                        research.path("chosen").path("audience").asText("general"),
                        Json.write(idea), lang.name(), revision),
                "You are a hit songwriter who writes original, singable lyrics in many languages.", false, 1);
        if (!song.path("scenes").isArray() || song.path("scenes").isEmpty() || song.path("style").asText("").isBlank()) {
            throw new IllegalStateException("The AI returned a song without sections or style");
        }
        normalize((ObjectNode) song);
        return song;
    }

    /**
     * "AI fruit drama" style Short: a cast of anthropomorphic characters (fruit/vegetable heads on human
     * bodies, 3D animated-movie look) acting out a short dialogue story that ends on a cliffhanger.
     */
    static JsonNode writeStory(JsonNode idea, JsonNode research, String feedback, JsonNode previous, Lang lang) {
        Config c = Config.get();
        String theme = c.str("STORY_CHARACTER_THEME", "fruits and vegetables");
        String revision = feedback == null || feedback.isBlank() ? "" : """

                REVISION REQUEST - fix all of this feedback:
                %s
                Previous version:
                %s
                """.formatted(feedback, Json.write(previous));
        Log.info(NAME, "Writing " + lang.name() + " story: " + idea.path("title").asText());
        JsonNode story = Ai.askJson("""
                Write an ORIGINAL viral YouTube Shorts mini-drama (45-60 seconds) in the style of popular
                "AI fruit family" Shorts: anthropomorphic characters with %s heads on human bodies, acting out a
                relatable everyday family/school/friends situation that builds suspense and ends on a cliffhanger.
                Topic/niche: %s | Audience: %s | Idea: %s

                Story rules:
                - 2-4 characters. Each: name (e.g. "Mom Apple"), gender (male|female), age (child|teen|adult|elder),
                  look = a FIXED visual description in ENGLISH used in every image: which fruit/vegetable head, face,
                  hair/leaves, exact clothes and colors (e.g. "shiny red apple head with green leaf, brown eyes,
                  beige patterned cardigan, white top, dark jeans").
                - 16-24 scenes. Each scene = ONE short spoken line (3-14 words) by one speaker, natural and emotional.
                  First line is an instant hook (a question or tension). Escalate: suspicion -> secret -> confrontation.
                  The last line is a shocking cliffhanger/twist ("What is this?!") that makes viewers comment/replay.
                - Family-friendly: no violence, romance between minors, gore or insults. Completely original story.
                - Dialogue, title, description, tags and thumbnail_text in %s (native script);
                  characters' look, image_prompt, camera and music_mood in ENGLISH.
                - Per scene: speaker (character name), narration (the spoken line), emotion (e.g. worried, angry, sly),
                  characters (names visible in the shot), image_prompt (ENGLISH: setting, action, expressions, framing -
                  do NOT re-describe characters, just name them), camera (push_in|pull_out|pan_left|pan_right|pan_up|
                  crash_zoom|handheld|drift; crash_zoom for shocks), on_screen_text "".
                - title: max 70 chars curiosity hook + #Shorts. thumbnail_text: 2-4 words. music_mood: e.g. "suspense comedy".%s

                JSON schema:
                {"title":"...","description":"...","tags":["..."],"thumbnail_text":"...","music_mood":"...",
                 "characters":[{"name":"...","gender":"female","age":"adult","look":"..."}],
                 "scenes":[{"speaker":"...","narration":"...","emotion":"...","characters":["..."],
                            "image_prompt":"...","camera":"push_in","on_screen_text":""}]}
                """.formatted(theme, research.path("chosen").path("sub_niche").asText(idea.path("title").asText()),
                        research.path("chosen").path("audience").asText("general"), Json.write(idea), lang.name(), revision),
                "You are a viral short-form storyteller who writes gripping, original, family-friendly mini-dramas.", false, 1);
        if (!story.path("scenes").isArray() || story.path("scenes").size() < 4 || story.path("characters").isEmpty()) {
            throw new IllegalStateException("The AI returned a story without characters or scenes");
        }
        for (JsonNode s : story.path("scenes")) {
            ObjectNode scene = (ObjectNode) s;
            if (scene.path("visual_query").asText("").isBlank()) scene.put("visual_query", "family home interior");
        }
        normalize((ObjectNode) story);
        return story;
    }

    /** ACE-Step lyric format: [Section] headers followed by lines. */
    public static String lyrics(JsonNode song) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode s : song.path("scenes")) {
            sb.append('[').append(s.path("section").asText("Verse")).append("]\n")
                    .append(s.path("narration").asText().strip()).append("\n\n");
        }
        return sb.toString().strip();
    }
}
