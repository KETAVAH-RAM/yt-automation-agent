package com.ytagent.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.util.Http;
import com.ytagent.util.Json;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** OpenAI-compatible chat APIs with free tiers: Groq and OpenRouter (":free" models). */
final class OpenAiCompat {
    static final String GROQ_MODEL = "openai/gpt-oss-120b";
    static final String OPENROUTER_MODEL = "google/gemma-4-31b-it:free";

    private OpenAiCompat() {}

    static String groq(String system, String prompt, boolean json) {
        Config c = Config.get();
        return chat("https://api.groq.com/openai/v1/chat/completions", c.str("GROQ_API_KEY", ""),
                c.str("GROQ_MODEL", GROQ_MODEL), Map.of(), system, prompt, json);
    }

    static String openRouter(String system, String prompt, boolean json) {
        Config c = Config.get();
        return chat("https://openrouter.ai/api/v1/chat/completions", c.str("OPENROUTER_API_KEY", ""),
                c.str("OPENROUTER_MODEL", OPENROUTER_MODEL),
                Map.of("HTTP-Referer", "http://localhost:8787", "X-Title", "yt-automation-agent"), system, prompt, json);
    }

    private static String chat(String url, String key, String model, Map<String, String> extra,
                               String system, String prompt, boolean json) {
        ObjectNode body = Json.object().put("model", model).put("temperature", 0.7);
        body.putArray("messages")
                .add(Json.object().put("role", "system").put("content", system))
                .add(Json.object().put("role", "user").put("content", prompt));
        if (json) body.putObject("response_format").put("type", "json_object");
        Map<String, String> headers = new HashMap<>(extra);
        headers.put("Authorization", "Bearer " + key);
        JsonNode r;
        try {
            r = Http.postJson(url, headers, body, Duration.ofMinutes(5));
        } catch (Http.HttpException e) {
            // Some free models reject response_format; the prompt still asks for JSON.
            if (e.status != 400 || !json) throw e;
            body.remove("response_format");
            r = Http.postJson(url, headers, body, Duration.ofMinutes(5));
        }
        return r.path("choices").path(0).path("message").path("content").asText("");
    }
}
