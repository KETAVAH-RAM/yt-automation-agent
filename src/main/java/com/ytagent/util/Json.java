package com.ytagent.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Json {
    public static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private static final Pattern FENCE = Pattern.compile("```(?:json)?\\s*(.*?)```", Pattern.DOTALL);

    private Json() {}

    public static ObjectNode object() { return MAPPER.createObjectNode(); }

    public static ArrayNode array() { return MAPPER.createArrayNode(); }

    public static JsonNode parse(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSON: " + e.getOriginalMessage(), e);
        }
    }

    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public static JsonNode read(Path file) {
        try {
            // Files.readAllBytes opens with delete-sharing on Windows, so a concurrent atomic rename still works.
            return MAPPER.readTree(Files.readAllBytes(file));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Atomic write so the dashboard never reads a half-written file. */
    public static void write(Path file, Object value) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + "." + java.util.UUID.randomUUID().toString().substring(0, 8) + ".tmp");
            Files.writeString(tmp, write(value));
            for (int attempt = 0; ; attempt++) {
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    return;
                } catch (java.nio.file.AccessDeniedException e) {
                    // Another process (antivirus, a reader on a network share) briefly holds the file.
                    if (attempt >= 20) {
                        Files.deleteIfExists(tmp);
                        throw e;
                    }
                    try {
                        Thread.sleep(50L * (attempt + 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException(ie);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Pulls the JSON object/array out of an LLM reply that may contain fences or prose. */
    public static JsonNode extract(String text) {
        Matcher m = FENCE.matcher(text);
        String[] candidates = m.find() ? new String[]{m.group(1), text} : new String[]{text};
        for (String c : candidates) {
            String s = c.strip();
            try {
                JsonNode node = MAPPER.readTree(s);
                if (node != null && node.isContainerNode()) return node;
            } catch (JsonProcessingException ignored) {
                // fall through to bracket scan
            }
            int obj = s.indexOf('{'), arr = s.indexOf('[');
            int start = obj < 0 ? arr : arr < 0 ? obj : Math.min(obj, arr);
            if (start < 0) continue;
            int end = s.lastIndexOf(s.charAt(start) == '{' ? '}' : ']');
            if (end <= start) continue;
            try {
                return MAPPER.readTree(s.substring(start, end + 1));
            } catch (JsonProcessingException ignored) {
                // try next candidate
            }
        }
        throw new IllegalArgumentException("No valid JSON in reply:\n" + text.substring(0, Math.min(text.length(), 1500)));
    }

    public static String text(JsonNode node, String field, String def) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? def : v.asText(def);
    }
}
