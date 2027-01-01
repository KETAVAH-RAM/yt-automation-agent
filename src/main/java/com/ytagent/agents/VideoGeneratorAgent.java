package com.ytagent.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.media.AiImages;
import com.ytagent.media.AiVideo;
import com.ytagent.media.Cast;
import com.ytagent.media.Ffmpeg;
import com.ytagent.media.Lang;
import com.ytagent.media.SongGen;
import com.ytagent.media.StockFootage;
import com.ytagent.media.Tts;
import com.ytagent.media.WordTimer;
import com.ytagent.store.Store;
import com.ytagent.util.Json;
import com.ytagent.util.Log;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Agent 3: writes the script (or song) in the video's language, then produces voice/song, word timings
 * and visuals for every scene. Language versions of a video reuse the source video's visuals.
 */
public final class VideoGeneratorAgent {
    private static final String NAME = "generator";

    private VideoGeneratorAgent() {}

    public static Lang lang(Store.Video video) { return Lang.of(video.data().path("language").asText("en")); }

    public static void run(Store.Video video, JsonNode research, JsonNode competitors, String feedback) {
        Config.Format f = Config.get().format(video.format());
        Lang lang = lang(video);
        String sourceId = video.data().path("source_video").asText("");
        JsonNode sourceAssets = null;
        JsonNode script;
        if (!sourceId.isEmpty()) {
            Store.Video source = Store.find(sourceId);
            if (!source.data().path("script").isObject()) throw new IllegalStateException("Source video " + sourceId + " has no script");
            Log.info(NAME, "Adapting " + sourceId + " into " + lang.label());
            script = ScriptWriter.adapt(source.data().path("script"), f, lang, feedback);
            sourceAssets = source.data().path("assets");
        } else {
            Log.info(NAME, "Writing " + f.name() + " in " + lang.label() + ": " + video.data().path("idea").path("title").asText());
            script = ScriptWriter.write(video.data().path("idea"), f, research, competitors, feedback,
                    video.data().path("script"), lang);
        }
        Json.write(video.file("script.json"), script);
        video.data().set("script", script);
        video.save();
        if (f.isSong()) produceSong(video, f, lang, sourceAssets);
        else produceAssets(video, f, lang, sourceAssets);
    }

    public static void produceAssets(Store.Video video, Config.Format f) { produceAssets(video, f, Lang.of("en"), null); }

    /** Voiceover (all scenes, one batch for Gemini) + word timings + visuals per scene. */
    public static void produceAssets(Store.Video video, Config.Format f, Lang lang, JsonNode sourceAssets) {
        JsonNode scenes = video.data().path("script").path("scenes");
        List<String> texts = new ArrayList<>();
        List<Path> wavs = new ArrayList<>();
        for (int i = 0; i < scenes.size(); i++) {
            texts.add(scenes.get(i).path("narration").asText());
            wavs.add(video.file(String.format(Locale.ROOT, "audio/scene_%03d.wav", i)));
        }
        Log.info(NAME, "Voicing " + texts.size() + " scenes with " + Tts.describe(lang));
        Cast cast = f.isStory() ? new Cast(video.data().path("script").path("characters")) : null;
        if (cast != null) {
            // Dialogue: every line in its speaker's own voice.
            for (int i = 0; i < texts.size(); i++) {
                String speaker = scenes.get(i).path("speaker").asText(Cast.NARRATOR);
                Tts.synthesize(texts.get(i), wavs.get(i), lang, cast.voice(speaker));
            }
            Log.info(NAME, "Cast: " + String.join(", ", cast.members().stream()
                    .map(m -> m.name() + " (" + m.voice().kokoro() + "/" + m.voice().gemini() + ")").toList()));
        } else {
            Tts.synthesizeAll(texts, wavs, lang);
        }

        Visuals vis = new Visuals(video, f, cast);
        ArrayNode assets = Json.array();
        double total = 0;
        for (int i = 0; i < scenes.size(); i++) {
            double speech = Ffmpeg.duration(wavs.get(i));
            total += speech;
            ObjectNode a = assets.addObject();
            a.put("index", i).put("audio", rel(video, wavs.get(i))).put("speech_seconds", round2(speech));
            List<WordTimer.Word> words = WordTimer.time(wavs.get(i), texts.get(i), speech, lang);
            if (words != null) a.set("words", WordTimer.toJson(words));
            vis.add(a.putArray("clips"), scenes.get(i), i, speech, sourceAssets);
            Log.info(NAME, "  scene %d/%d: %.1fs voice, %d visual(s)".formatted(i + 1, scenes.size(), speech, a.path("clips").size()));
        }
        finish(video, assets, total, Tts.describe(lang), WordTimer.enabled(lang) ? "whisper" : "estimated", vis, false);
    }

    /** Song: ACE-Step sings the lyrics; the track is cut into one clip per lyric section. */
    static void produceSong(Store.Video video, Config.Format f, Lang lang, JsonNode sourceAssets) {
        JsonNode script = video.data().path("script");
        JsonNode scenes = script.path("scenes");
        Path song = video.file("audio/song.wav");
        double target = Config.get().num("SONG_SECONDS", 55);
        double dur = SongGen.generate(script.path("style").asText(), ScriptWriter.lyrics(script), lang, target, song);
        Log.info(NAME, "Song ready: %.1fs".formatted(dur));

        List<String> sections = new ArrayList<>();
        scenes.forEach(s -> sections.add(s.path("narration").asText().replaceAll("\\s+", " ").strip()));
        List<WordTimer.Word> words = WordTimer.time(song, String.join(" ", sections), dur, lang);
        double[] cuts = sectionStarts(sections, words, dur);

        Visuals vis = new Visuals(video, f, null);
        ArrayNode assets = Json.array();
        int wordIdx = 0;
        for (int i = 0; i < scenes.size(); i++) {
            double from = cuts[i], to = i + 1 < cuts.length ? cuts[i + 1] : dur;
            Path wav = video.file(String.format(Locale.ROOT, "audio/scene_%03d.wav", i));
            Ffmpeg.run(wav.getParent(), List.of("-i", song.toString(), "-ss", fmt(from), "-to", fmt(to), "-c:a", "pcm_s16le", wav.toString()));
            ObjectNode a = assets.addObject();
            a.put("index", i).put("audio", rel(video, wav)).put("speech_seconds", round2(to - from));
            int count = sections.get(i).isEmpty() ? 0 : sections.get(i).split("\\s+").length;
            if (words != null && count > 0) {
                List<WordTimer.Word> mine = new ArrayList<>();
                for (int k = wordIdx; k < Math.min(words.size(), wordIdx + count); k++) {
                    WordTimer.Word w = words.get(k);
                    mine.add(new WordTimer.Word(w.text(), Math.max(0, w.start() - from), Math.max(0, w.end() - from)));
                }
                a.set("words", WordTimer.toJson(mine));
            }
            wordIdx += count;
            vis.add(a.putArray("clips"), scenes.get(i), i, to - from, sourceAssets);
        }
        song.toFile().delete();
        video.data().put("continuous_audio", true);
        finish(video, assets, dur, "ACE-Step song (" + lang.name() + ")", words != null ? "whisper" : "estimated", vis, true);
    }

    /** Start time of each section: from aligned word timings when available, else proportional to text length. */
    public static double[] sectionStarts(List<String> sections, List<WordTimer.Word> words, double dur) {
        double[] starts = new double[sections.size()];
        if (words != null) {
            int idx = 0;
            for (int i = 0; i < sections.size(); i++) {
                starts[i] = i == 0 ? 0 : idx < words.size() ? Math.max(starts[i - 1] + 1, words.get(idx).start() - 0.3) : starts[i - 1] + 1;
                idx += sections.get(i).isEmpty() ? 0 : sections.get(i).split("\\s+").length;
            }
        } else {
            double sum = sections.stream().mapToDouble(s -> s.length() + 10).sum(), acc = 0;
            for (int i = 0; i < sections.size(); i++) {
                starts[i] = dur * acc / sum;
                acc += sections.get(i).length() + 10;
            }
        }
        for (int i = 1; i < starts.length; i++) starts[i] = Math.min(starts[i], dur - 1.0 * (starts.length - i));
        return starts;
    }

    private static void finish(Store.Video video, ArrayNode assets, double total, String voice, String timing,
                               Visuals vis, boolean song) {
        if (vis.aiUsed) vis.credits.add("AI images: Pollinations.ai");
        if (vis.motionClips > 0) vis.credits.add("AI video motion: " + Config.get().str("VIDEO_MODEL", "prunaai/p-video") + " via Pollinations.ai");
        video.data().putObject("motion").put("clips", vis.motionClips).put("pollen", Math.round(vis.motionSpent * 1000) / 1000.0)
                .put("status", AiVideo.status());
        if (vis.motionClips > 0) Log.info(NAME, "Real motion: %d clip(s), about %.2f pollen".formatted(vis.motionClips, vis.motionSpent));
        if (song) vis.credits.add("Music and vocals generated with ACE-Step 1.5 (AI)");
        video.data().set("assets", assets);
        video.data().put("voice_seconds", Math.round(total * 10) / 10.0);
        video.data().put("tts_engine", voice);
        video.data().put("word_timing", timing);
        video.data().set("credits", Json.MAPPER.valueToTree(vis.credits));
        video.save();
    }

    /**
     * Picks visuals per scene. VISUAL_SOURCE: auto (stock if a key is set, AI images otherwise and as fallback),
     * stock, ai, mixed (alternate), none (animated gradients). Source assets (other language) are reused first.
     */
    private static final class Visuals {
        final Store.Video video;
        final Config.Format f;
        final Set<String> used = new HashSet<>();
        final List<String> credits = new ArrayList<>();
        final String mode = Config.get().str("VISUAL_SOURCE", "auto").toLowerCase(Locale.ROOT);
        final boolean stockOk = StockFootage.available() && !mode.equals("ai") && !mode.equals("none");
        final boolean aiOk = AiImages.enabled() && !mode.equals("stock") && !mode.equals("none");
        final long seedBase;
        final Cast cast;
        boolean aiUsed;
        JsonNode prevCharacters;
        JsonNode prevClips;

        Visuals(Store.Video video, Config.Format f, Cast cast) {
            this.video = video;
            this.f = f;
            this.cast = cast;
            this.seedBase = Math.abs((long) video.data().path("group").asText(video.id()).hashCode());
            if (!stockOk && !aiOk) Log.warn(NAME, "No visual source enabled: using animated gradient backgrounds");
        }

        double motionBudget = Config.get().num("VIDEO_BUDGET_PER_VIDEO", 2.0);
        int motionClips;
        double motionSpent;
        boolean budgetLogged;

        /** Real motion applies to these formats (paid per second, so long-form is opt-in). */
        boolean motionFor() {
            String formats = Config.get().str("VIDEO_MOTION_FORMATS", "story,short");
            return AiVideo.enabled() && java.util.Arrays.asList(formats.split("\\s*,\\s*")).contains(f.name());
        }

        /** "Mom Apple talks with a worried expression, mouth moving, natural gestures..." */
        String motionPrompt(JsonNode s) {
            String speaker = s.path("speaker").asText("");
            return (speaker.isEmpty() ? "The characters" : speaker) + " is talking with a "
                    + s.path("emotion").asText("expressive") + " expression, mouth moving as they speak, natural head "
                    + "movement and hand gestures, blinking; other characters react. " + s.path("image_prompt").asText("")
                    + ". 3D Pixar-style animation, smooth natural motion, keep the characters' look exactly the same, static camera";
        }

        /**
         * Animates a still into a real video clip when motion is enabled and the per-video budget allows;
         * otherwise returns the still image (the editor animates it with camera moves).
         */
        com.fasterxml.jackson.databind.node.ObjectNode motionOrStill(Path img, String imagePrompt, String motionPrompt,
                                                                     long seedOffset, double seconds) {
            com.fasterxml.jackson.databind.node.ObjectNode still = Json.object()
                    .put("path", Config.get().portable(img)).put("type", "ai_image");
            if (!motionFor()) return still;
            int secs = AiVideo.clipSeconds(seconds);
            double cost = secs * AiVideo.pricePerSecond();
            if (motionSpent + cost > motionBudget + 1e-9) {
                if (!budgetLogged) {
                    budgetLogged = true;
                    Log.info(NAME, "Motion budget (%.2f pollen per video) reached: remaining shots stay animated stills"
                            .formatted(motionBudget));
                }
                return still;
            }
            String url = AiImages.publicUrl(img);
            if (url == null) {
                // Cached from an earlier run without its public link: regenerate once to get one (images are free).
                try {
                    Files.deleteIfExists(img);
                    img = AiImages.generate(imagePrompt, f, seedBase + seedOffset);
                    still.put("path", Config.get().portable(img));
                    url = AiImages.publicUrl(img);
                } catch (Exception e) {
                    return still;
                }
            }
            Path clip = AiVideo.animate(url, motionPrompt, secs, f);
            if (clip == null) return still;
            motionClips++;
            motionSpent += cost;
            return Json.object().put("path", Config.get().portable(clip)).put("type", "ai_video")
                    .put("still", Config.get().portable(img));
        }

        /** Story shot prompt: fixed art style + the fixed look of every visible character + this shot's action. */
        String storyPrompt(JsonNode s) {
            Config c = Config.get();
            String style = c.str("STORY_STYLE", "3D Pixar-style animated movie still of anthropomorphic characters");
            String looks = cast.looks(s.path("characters"), s.path("speaker").asText(null));
            // Lead with the head description: image models otherwise draw normal humans holding fruit.
            return style + ". " + (looks.isEmpty() ? "" : "Characters: " + looks + ". ")
                    + "Each character's ENTIRE HEAD IS the fruit or vegetable itself, with big cartoon eyes, eyebrows and "
                    + "mouth on the fruit skin; human body and clothes; no human face, no human hair. Scene: "
                    + s.path("image_prompt").asText("") + ". " + s.path("speaker").asText("") + " looks "
                    + s.path("emotion").asText("expressive") + ". Realistic detailed home interior, cinematic lighting, vertical 9:16";
        }

        void add(ArrayNode clips, JsonNode s, int i, double seconds, JsonNode sourceAssets) {
            if (sourceAssets != null && sourceAssets.path(i).path("clips").size() > 0) {
                for (JsonNode cl : sourceAssets.path(i).path("clips")) {
                    clips.add(cl.deepCopy());
                    String type = cl.path("type").asText();
                    if ("ai_image".equals(type) || "ai_video".equals(type)) aiUsed = true;
                    if ("ai_video".equals(type)) motionClips++;
                    else if ("video".equals(type)) credits.add("pexels: reused from the source-language video");
                }
                return;
            }
            if (cast != null && aiOk) {
                // Without a Pollinations token images take 45 s each: reuse the previous shot for an immediate
                // reply between the same characters (the camera move still changes), halving render time.
                boolean reuse = !AiImages.hasToken() && Config.get().bool("STORY_REUSE_SHOTS", true) && i % 2 == 1
                        && prevClips != null && prevClips.size() > 0 && s.path("characters").equals(prevCharacters)
                        && !"crash_zoom".equals(s.path("camera").asText());
                if (reuse) {
                    prevClips.forEach(cl -> clips.add(cl.deepCopy()));
                } else {
                    try {
                        // Same seed for the whole video keeps the art style and characters as stable as possible.
                        Path img = AiImages.generate(storyPrompt(s), f, seedBase + i);
                        clips.add(motionOrStill(img, storyPrompt(s), motionPrompt(s), i, seconds));
                        aiUsed = true;
                    } catch (RuntimeException e) {
                        Log.warn(NAME, "AI image failed for scene " + (i + 1) + ": " + e.getMessage());
                        if (prevClips != null) prevClips.forEach(cl -> clips.add(cl.deepCopy()));
                    }
                }
                prevCharacters = s.path("characters");
                prevClips = clips.deepCopy();
                return;
            }
            boolean preferAi = aiOk && (!stockOk || mode.equals("ai") || (mode.equals("mixed") && i % 2 == 1));
            String query = s.path("visual_query").asText(video.data().path("idea").path("title").asText());
            if (stockOk && !preferAi) addStock(clips, query, seconds);
            if (clips.isEmpty() && aiOk) {
                String prompt = s.path("image_prompt").asText("");
                if (prompt.isBlank()) prompt = query + ", " + video.data().path("idea").path("title").asText("");
                // Keyless Pollinations is paced at 1 image / 45 s, so only use 2 images per long scene with a token.
                int images = seconds > 9 && AiImages.hasToken() ? 2 : 1;
                for (int k = 0; k < images; k++) {
                    try {
                        Path img = AiImages.generate(prompt, f, seedBase + i * 10L + k);
                        clips.add(motionOrStill(img, prompt, prompt + ", subtle natural cinematic motion, smooth camera",
                                i * 10 + k, seconds / images));
                        aiUsed = true;
                    } catch (RuntimeException e) {
                        Log.warn(NAME, "AI image failed for scene " + (i + 1) + ": " + e.getMessage());
                    }
                }
            }
            if (clips.isEmpty() && stockOk && preferAi) addStock(clips, query, seconds);
        }

        private void addStock(ArrayNode clips, String query, double seconds) {
            int want = (int) Math.min(f.isShort() ? 2 : 3, Math.max(1, Math.ceil(seconds / 7.0)));
            List<Path> found = StockFootage.fetch(query, f, want, used, credits);
            if (found.isEmpty()) found = StockFootage.fetch(query.split("\\s+")[0], f, want, used, credits);
            found.forEach(p -> clips.addObject().put("path", Config.get().portable(p)).put("type", "video"));
        }
    }

    private static String rel(Store.Video video, Path p) { return video.folder().relativize(p).toString().replace('\\', '/'); }

    private static double round2(double v) { return Math.round(v * 100) / 100.0; }

    private static String fmt(double v) { return String.format(Locale.ROOT, "%.3f", v); }
}
