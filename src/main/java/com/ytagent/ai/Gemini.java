package com.ytagent.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.util.Http;
import com.ytagent.util.Json;

import java.time.Duration;
import java.util.Map;

/** Google Gemini free tier (key from https://aistudio.google.com/apikey). Supports Google Search grounding. */
final class Gemini {
    static final String DEFAULT_MODEL = "gemini-flash-latest";

    private Gemini() {}

    static String chat(String system, String prompt, boolean json, boolean web) {
        Config c = Config.get();
        String model = c.str("GEMINI_MODEL", DEFAULT_MODEL);
        ObjectNode body = Json.object();
        body.putObject("system_instruction").putArray("parts").addObject().put("text", system);
        body.putArray("contents").addObject().put("role", "user").putArray("parts").addObject().put("text", prompt);
        ObjectNode gen = body.putObject("generationConfig").put("temperature", 0.8);
        // Google Search grounding cannot be combined with JSON mode, so JSON is enforced by the prompt instead.
        if (web) body.putArray("tools").addObject().putObject("google_search");
        else if (json) gen.put("responseMimeType", "application/json");

        JsonNode r = Http.postJson("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent",
                Map.of("x-goog-api-key", c.str("GEMINI_API_KEY", "")), body, Duration.ofMinutes(5));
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
