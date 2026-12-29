package com.ytagent.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.util.Http;
import com.ytagent.util.Json;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Map;

/** Local, free LLM via Ollama (https://ollama.com). Install it yourself, then `ollama pull <model>`. */
final class Ollama {
    static final String DEFAULT_HOST = "http://localhost:11434";
    static final String DEFAULT_MODEL = "qwen2.5:7b";

    private Ollama() {}

    static String chat(String system, String prompt, boolean json) {
        Config c = Config.get();
        String host = c.str("OLLAMA_HOST", DEFAULT_HOST).replaceAll("/+$", "");
        String model = c.str("OLLAMA_MODEL", DEFAULT_MODEL);

        ObjectNode body = Json.object().put("model", model).put("stream", false).put("keep_alive", "10m");
        body.putArray("messages")
                .add(Json.object().put("role", "system").put("content", system))
                .add(Json.object().put("role", "user").put("content", prompt));
        if (json) body.put("format", "json");
        // Default Ollama context (2-4K tokens) would silently truncate competitor transcripts.
        body.putObject("options").put("num_ctx", (int) c.num("OLLAMA_NUM_CTX", 16384)).put("temperature", 0.7);

        try {
            JsonNode r = Http.postJson(host + "/api/chat", Map.of(), body,
                    Duration.ofMinutes((long) c.num("OLLAMA_TIMEOUT_MINUTES", 20)));
            return r.path("message").path("content").asText("");
        } catch (UncheckedIOException e) {
            throw new IllegalStateException("Ollama is not reachable at " + host
                    + ". Install it from https://ollama.com, start it, then run: ollama pull " + model);
        } catch (Http.HttpException e) {
            if (e.status == 404) throw new IllegalStateException("Ollama model '" + model + "' is missing. Run: ollama pull " + model);
            throw e;
        }
    }
}
