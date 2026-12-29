package com.ytagent.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.ytagent.Config;
import com.ytagent.claude.Claude;
import com.ytagent.util.Json;
import com.ytagent.util.Log;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Single entry point for all text AI calls. AI_PROVIDER is a comma-separated fallback chain,
 * e.g. "ollama,gemini,groq": the first provider that is configured and answers wins.
 */
public final class Ai {
    public static final List<String> PROVIDERS = List.of("ollama", "gemini", "groq", "openrouter", "claude");
    private static final String JSON_RULES = "\n\nRespond with ONLY valid JSON matching the requested schema. "
            + "No markdown fences, no commentary before or after.";

    private Ai() {}

    public static List<String> chain() {
        List<String> out = new ArrayList<>();
        for (String p : Config.get().str("AI_PROVIDER", "ollama").toLowerCase(Locale.ROOT).split(",")) {
            String name = p.strip();
            if (name.isEmpty()) continue;
            if (!PROVIDERS.contains(name)) throw new IllegalArgumentException("Unknown AI_PROVIDER '" + name + "'. Use: " + PROVIDERS);
            out.add(name);
        }
        if (out.isEmpty()) out.add("ollama");
        return out;
    }

    /** Whether the provider has what it needs locally (key / CLI). Ollama is checked by calling it. */
    public static boolean configured(String name) {
        Config c = Config.get();
        return switch (name) {
            case "ollama" -> true;
            case "gemini" -> !c.str("GEMINI_API_KEY", "").isEmpty();
            case "groq" -> !c.str("GROQ_API_KEY", "").isEmpty();
            case "openrouter" -> !c.str("OPENROUTER_API_KEY", "").isEmpty();
            case "claude" -> Files.exists(Claude.cli());
            default -> false;
        };
    }

    public static String describe(String name) {
        Config c = Config.get();
        return switch (name) {
            case "ollama" -> "ollama (" + c.str("OLLAMA_MODEL", Ollama.DEFAULT_MODEL) + " @ " + c.str("OLLAMA_HOST", Ollama.DEFAULT_HOST) + ")";
            case "gemini" -> "gemini (" + c.str("GEMINI_MODEL", Gemini.DEFAULT_MODEL) + ")";
            case "groq" -> "groq (" + c.str("GROQ_MODEL", OpenAiCompat.GROQ_MODEL) + ")";
            case "openrouter" -> "openrouter (" + c.str("OPENROUTER_MODEL", OpenAiCompat.OPENROUTER_MODEL) + ")";
            case "claude" -> "claude (" + c.str("CLAUDE_MODEL", "plan default") + ")";
            default -> name;
        };
    }

    public static String summary() {
        return String.join(" -> ", chain().stream().map(Ai::describe).toList());
    }

    /** Calls one specific provider (no fallback). */
    public static String call(String provider, String prompt, String system, boolean web, int maxTurns, boolean json) {
        String reply = switch (provider) {
            case "ollama" -> Ollama.chat(system, prompt, json);
            case "gemini" -> Gemini.chat(system, prompt, json, web);
            case "groq" -> OpenAiCompat.groq(system, prompt, json);
            case "openrouter" -> OpenAiCompat.openRouter(system, prompt, json);
            case "claude" -> Claude.ask(prompt, system, web, maxTurns);
            default -> throw new IllegalArgumentException("Unknown provider " + provider);
        };
        reply = stripThinking(reply);
        if (reply.isBlank()) throw new IllegalStateException(provider + " returned an empty reply");
        return reply;
    }

    public static String stripThinking(String reply) {
        return reply == null ? "" : reply.replaceAll("(?s)<think>.*?</think>", "").strip();
    }

    public static String ask(String prompt, String system, boolean web, int maxTurns) {
        List<String> errors = new ArrayList<>();
        for (String p : usable(errors)) {
            try {
                return call(p, prompt, system, web, maxTurns, false);
            } catch (RuntimeException e) {
                Log.warn("ai", p + " failed: " + e.getMessage());
                errors.add(p + ": " + e.getMessage());
            }
        }
        throw new AiException(errors);
    }

    /** Ask for JSON. Retries once per provider on unparsable output, then falls back to the next provider. */
    public static JsonNode askJson(String prompt, String system, boolean web, int maxTurns) {
        String sys = system + JSON_RULES;
        List<String> errors = new ArrayList<>();
        for (String p : usable(errors)) {
            String pr = prompt;
            for (int attempt = 0; attempt < 2; attempt++) {
                String reply;
                try {
                    reply = call(p, pr, sys, web, maxTurns, true);
                } catch (RuntimeException e) {
                    Log.warn("ai", p + " failed: " + e.getMessage());
                    errors.add(p + ": " + e.getMessage());
                    break;
                }
                try {
                    return Json.extract(reply);
                } catch (IllegalArgumentException e) {
                    Log.warn("ai", p + " returned invalid JSON" + (attempt == 0 ? ", retrying" : ""));
                    if (attempt == 1) errors.add(p + ": invalid JSON");
                    pr = prompt + "\n\nIMPORTANT: your previous reply was not valid JSON. Return only the JSON object.";
                }
            }
        }
        throw new AiException(errors);
    }

    private static List<String> usable(List<String> errors) {
        List<String> out = new ArrayList<>();
        for (String p : chain()) {
            if (configured(p)) out.add(p);
            else errors.add(p + ": not configured (missing API key/CLI in .env)");
        }
        return out;
    }

    public static class AiException extends RuntimeException {
        public AiException(List<String> errors) {
            super("No AI provider could answer (AI_PROVIDER=" + Config.get().str("AI_PROVIDER", "ollama") + "):\n  - "
                    + String.join("\n  - ", errors.isEmpty() ? Arrays.asList("no providers") : errors));
        }
    }
}
