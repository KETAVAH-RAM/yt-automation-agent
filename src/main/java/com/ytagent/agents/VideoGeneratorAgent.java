package com.ytagent.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.media.AiImages;
import com.ytagent.media.Ffmpeg;
import com.ytagent.media.StockFootage;
import com.ytagent.media.Tts;
import com.ytagent.media.WordTimer;
import com.ytagent.store.Store;
import com.ytagent.util.Json;
import com.ytagent.util.Log;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Agent 3: writes the script with AI, then produces voiceover and stock footage for every scene. */
public final class VideoGeneratorAgent {
    private static final String NAME = "generator";

    private VideoGeneratorAgent() {}

    public static void run(Store.Video video, JsonNode research, JsonNode competitors, String feedback) {
        Config.Format f = Config.get().format(video.format());
        JsonNode script = writeScript(video, f, research, competitors, feedback);
        video.data().set("script", script);
        video.save();
        produceAssets(video, f);
    }

    static JsonNode writeScript(Store.Video video, Config.Format f, JsonNode research, JsonNode competitors, String feedback) {
        JsonNode idea = video.data().path("idea");
        Log.info(NAME, "Writing " + f.name() + " script: " + idea.path("title").asText());
        JsonNode script = ScriptWriter.write(idea, f, research, competitors, feedback, video.data().path("script"));
        Json.write(video.file("script.json"), script);
        return script;
    }

    /**
     * Voiceover + visuals per scene. VISUAL_SOURCE: auto (stock if a key is set, AI images otherwise
     * and as fallback), stock, ai, mixed (alternate), none (animated gradients).
     */
    public static void produceAssets(Store.Video video, Config.Format f) {
        Config c = Config.get();
        JsonNode scenes = video.data().path("script").path("scenes");
        ArrayNode assets = Json.array();
        Set<String> used = new HashSet<>();
        List<String> credits = new ArrayList<>();
        String mode = c.str("VISUAL_SOURCE", "auto").toLowerCase(Locale.ROOT);
        boolean stockOk = StockFootage.available() && !mode.equals("ai") && !mode.equals("none");
        boolean aiOk = AiImages.enabled() && !mode.equals("stock") && !mode.equals("none");
        if (!stockOk && !aiOk) Log.warn(NAME, "No visual source enabled: using animated gradient backgrounds");
        long seedBase = Math.abs((long) video.id().hashCode());
        boolean aiUsed = false;

        double total = 0;
        for (int i = 0; i < scenes.size(); i++) {
            JsonNode s = scenes.get(i);
            String name = String.format(Locale.ROOT, "scene_%03d", i);
            Path wav = video.file("audio/" + name + ".wav");
            Tts.synthesize(s.path("narration").asText(), wav);
            double speech = Ffmpeg.duration(wav);
            total += speech;

            ObjectNode a = assets.addObject();
            a.put("index", i).put("audio", video.folder().relativize(wav).toString().replace('\\', '/'))
                    .put("speech_seconds", Math.round(speech * 100) / 100.0);
            List<WordTimer.Word> words = WordTimer.time(wav, s.path("narration").asText(), speech);
            if (words != null) a.set("words", WordTimer.toJson(words));
            ArrayNode clips = a.putArray("clips");
            boolean preferAi = aiOk && (!stockOk || mode.equals("ai") || (mode.equals("mixed") && i % 2 == 1));
            String query = s.path("visual_query").asText(video.data().path("idea").path("title").asText());

            if (stockOk && !preferAi) addStock(clips, query, f, speech, used, credits);
            if (clips.isEmpty() && aiOk) {
                String prompt = s.path("image_prompt").asText("");
                if (prompt.isBlank()) prompt = query + ", " + video.data().path("idea").path("title").asText("");
                // Keyless Pollinations is paced at 1 image / 45 s, so only use 2 images per long scene with a token.
                int images = speech > 9 && AiImages.hasToken() ? 2 : 1;
                for (int k = 0; k < images; k++) {
                    try {
                        Path img = AiImages.generate(prompt, f, seedBase + i * 10L + k);
                        clips.addObject().put("path", c.portable(img)).put("type", "ai_image");
                        aiUsed = true;
                    } catch (RuntimeException e) {
                        Log.warn(NAME, "AI image failed for scene " + (i + 1) + ": " + e.getMessage());
                    }
                }
            }
            if (clips.isEmpty() && stockOk && preferAi) addStock(clips, query, f, speech, used, credits);
            Log.info(NAME, "  scene %d/%d: %.1fs voice, %d visual(s)".formatted(i + 1, scenes.size(), speech, clips.size()));
        }
        if (aiUsed) credits.add("AI images: Pollinations.ai");
        video.data().set("assets", assets);
        video.data().put("voice_seconds", Math.round(total * 10) / 10.0);
        video.data().put("tts_engine", Tts.describe());
        video.data().put("word_timing", WordTimer.enabled() ? "whisper" : "estimated");
        video.data().set("credits", Json.MAPPER.valueToTree(credits));
        video.save();
    }

    private static void addStock(ArrayNode clips, String query, Config.Format f, double speech,
                                 Set<String> used, List<String> credits) {
        int want = (int) Math.min(f.isShort() ? 2 : 3, Math.max(1, Math.ceil(speech / 7.0)));
        List<Path> found = StockFootage.fetch(query, f, want, used, credits);
        if (found.isEmpty()) found = StockFootage.fetch(query.split("\\s+")[0], f, want, used, credits);
        found.forEach(p -> clips.addObject().put("path", Config.get().portable(p)).put("type", "video"));
    }
}
