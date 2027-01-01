package com.ytagent.media;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Characters of a Story video (e.g. "Mom Apple", "Carrot boy"): one distinct, stable voice and caption
 * color per character, and a visual description that is repeated in every image prompt so the same
 * character looks the same in every scene.
 */
public final class Cast {
    public record Member(String name, String gender, String age, String look, Tts.Voice voice, String color) {}

    private static final List<String> KOKORO_FEMALE = List.of("af_heart", "af_bella", "af_nicole", "af_sarah", "bf_emma", "af_sky", "bf_lily");
    private static final List<String> KOKORO_MALE = List.of("am_michael", "am_puck", "am_fenrir", "am_adam", "bm_george", "am_echo", "bm_lewis");
    private static final List<String> GEMINI_FEMALE = List.of("Kore", "Aoede", "Leda", "Zephyr", "Despina", "Callirrhoe", "Autonoe");
    private static final List<String> GEMINI_MALE = List.of("Charon", "Puck", "Fenrir", "Orus", "Enceladus", "Iapetus", "Umbriel");
    /** ASS colours (&HBBGGRR&): white, yellow, cyan, pink, lime, orange, lavender. */
    private static final List<String> COLORS = List.of("&H00FFFFFF&", "&H0033E5FF&", "&H00FFE14D&", "&H00B469FF&",
            "&H0066FF99&", "&H003FA6FF&", "&H00FFA8C8&");

    public static final String NARRATOR = "Narrator";

    private final Map<String, Member> members = new LinkedHashMap<>();

    public Cast(JsonNode characters) {
        int f = 0, m = 0, i = 0;
        for (JsonNode c : characters) {
            String name = c.path("name").asText("").strip();
            if (name.isEmpty() || members.containsKey(key(name))) continue;
            String gender = c.path("gender").asText("female").toLowerCase(Locale.ROOT).startsWith("m") ? "male" : "female";
            String age = c.path("age").asText("adult").toLowerCase(Locale.ROOT);
            boolean male = gender.equals("male");
            int slot = male ? m++ : f++;
            // Children and teens sound younger via pitch; elders slightly deeper.
            double pitch = switch (age) {
                case "child", "kid", "baby" -> 1.22;
                case "teen", "teenager" -> 1.08;
                case "elder", "old", "grandparent" -> 0.94;
                default -> 1.0;
            };
            Tts.Voice v = new Tts.Voice(
                    (male ? KOKORO_MALE : KOKORO_FEMALE).get(slot % 7),
                    (male ? GEMINI_MALE : GEMINI_FEMALE).get(slot % 7),
                    // Same base voice reused (more characters than voices / offline Piper): shift pitch to tell them apart.
                    pitch * (1 + 0.06 * (slot / 7)) * (1 + 0.05 * i));
            members.put(key(name), new Member(name, gender, age, c.path("look").asText(""), v, COLORS.get(i % COLORS.size())));
            i++;
        }
    }

    private static String key(String name) { return name.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", ""); }

    public Member get(String name) {
        Member m = members.get(key(name == null ? "" : name));
        if (m != null) return m;
        // Tolerate "Mom" vs "Mom Apple": match by containment.
        for (Member x : members.values()) {
            String a = key(name == null ? "" : name), b = key(x.name());
            if (!a.isEmpty() && (a.contains(b) || b.contains(a))) return x;
        }
        return null;
    }

    public Tts.Voice voice(String speaker) {
        Member m = get(speaker);
        return m == null ? null : m.voice();
    }

    public String color(String speaker) {
        Member m = get(speaker);
        return m == null ? null : m.color();
    }

    /** "Mom Apple: <look>; Carrot: <look>" for the characters visible in a scene. */
    public String looks(JsonNode names, String speaker) {
        List<String> parts = new ArrayList<>();
        List<String> wanted = new ArrayList<>();
        names.forEach(n -> wanted.add(n.asText()));
        if (wanted.isEmpty() && speaker != null) wanted.add(speaker);
        for (String n : wanted) {
            Member m = get(n);
            if (m != null && !m.look().isBlank() && parts.stream().noneMatch(p -> p.startsWith(m.name() + ":"))) {
                parts.add(m.name() + ": " + m.look());
            }
        }
        return String.join("; ", parts);
    }

    public List<Member> members() { return new ArrayList<>(members.values()); }
}
