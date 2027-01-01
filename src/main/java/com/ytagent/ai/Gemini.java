package com.ytagent.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.util.Http;
import com.ytagent.util.Json;
import com.ytagent.util.Log;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Google Gemini free tier (key from https://aistudio.google.com/apikey). Supports Google Search grounding.
 * GEMINI_MODEL is a comma-separated fallback list: each free model has its own quota, so when one is
 * exhausted (429), overloaded (503) or unavailable for the key (404), the next model is used.
 */
final class Gemini {
    static final String DEFAULT_MODEL = "gemini-3-flash-preview,gemini-flash-latest,gemini-3.5-flash-lite,"
            + "gemini-3.1-flash-lite,gemini-flash-lite-latest,gemma-4-26b-a4b-it";
    /** Models that recently hit their quota are skipped for a while instead of being retried on every call. */
    private static final Map<String, Long> COOLDOWN = new ConcurrentHashMap<>();

    private Gemini() {}

    static List<String> models() {
        List<String> out = new ArrayList<>();
        for (String m : Config.get().str("GEMINI_MODEL", DEFAULT_MODEL).split(",")) {
            if (!m.isBlank() && !out.contains(m.strip())) out.add(m.strip());
        }
        return out;
    }

    static String chat(String system, String prompt, boolean json, boolean web) {
        Config c = Config.get();
        List<String> models = models();
        RuntimeException last = null;
        long now = System.currentTimeMillis();
        for (int pass = 0; pass < 2; pass++) {
            for (String model : models) {
                // First pass skips models on cooldown; second pass tries them anyway as a last resort.
                if (pass == 0 && COOLDOWN.getOrDefault(model, 0L) > now) continue;
                try {
                    String text = call(c, model, system, prompt, json, web);
                    COOLDOWN.remove(model);
                    return text;
                } catch (Http.HttpException e) {
                    last = e;
                    if (e.status != 429 && e.status != 503 && e.status != 404 && e.status != 500) throw e;
                    long minutes = e.status == 404 ? 24 * 60 : e.status == 429 ? 10 : 1;
                    COOLDOWN.put(model, System.currentTimeMillis() + minutes * 60_000);
                    Log.warn("ai", "gemini model " + model + " unavailable (HTTP " + e.status + "), trying next model");
                } catch (IllegalStateException e) {
                    last = e;
                    Log.warn("ai", "gemini model " + model + ": " + e.getMessage() + ", trying next model");
                }
            }
            if (pass == 0 && last == null) break;
        }
        throw last != null ? last : new IllegalStateException("No Gemini model configured (GEMINI_MODEL)");
    }

    private static String call(Config c, String model, String system, String prompt, boolean json, boolean web) {
        ObjectNode body = Json.object();
        // Gemma models reject system_instruction, so the system prompt is prepended to the user turn instead.
        boolean gemma = model.startsWith("gemma");
        if (!gemma) body.putObject("system_instruction").putArray("parts").addObject().put("text", system);
        body.putArray("contents").addObject().put("role", "user").putArray("parts").addObject()
                .put("text", gemma ? system + "\n\n" + prompt : prompt);
        ObjectNode gen = body.putObject("generationConfig").put("temperature", 0.8);
        // Google Search grounding cannot be combined with JSON mode, so JSON is enforced by the prompt instead.
        if (web && !gemma) body.putArray("tools").addObject().putObject("google_search");
        else if (json && !gemma) gen.put("responseMimeType", "application/json");

        // Only one quick retry per model: a quota error is better handled by moving to the next model.
        JsonNode r = Http.postJson("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent",
                Map.of("x-goog-api-key", c.str("GEMINI_API_KEY", "")), body, Duration.ofMinutes(5), 1);
        StringBuilder out = new StringBuilder();
        for (JsonNode part : r.path("candidates").path(0).path("content").path("parts")) {
            if (!part.path("thought").asBoolean(false)) out.append(part.path("text").asText(""));
        }
        if (out.isEmpty()) {
            String reason = r.path("promptFeedback").path("blockReason").asText(r.path("candidates").path(0).path("finishReason").asText("unknown"));
            throw new IllegalStateException("Gemini returned no text (" + reason + ")");
        }
        return out.toString();
    }
}
