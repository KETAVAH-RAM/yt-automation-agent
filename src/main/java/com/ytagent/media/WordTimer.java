package com.ytagent.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.ytagent.Config;
import com.ytagent.util.Json;
import com.ytagent.util.Log;
import com.ytagent.util.Proc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Word-level timings for captions. whisper.cpp transcribes the voiceover on CPU, then its timings are
 * aligned onto the script's own words (so captions keep the exact script text even if whisper mishears).
 */
public final class WordTimer {
    public record Word(String text, double start, double end) {}

    private WordTimer() {}

    static Path cli() { return Config.get().path("WHISPER_CLI", "tools/whisper/Release/whisper-cli.exe"); }

    static Path model() { return Config.get().path("WHISPER_MODEL", "tools/whisper/ggml-base.en.bin"); }

    public static boolean enabled() {
        return Config.get().bool("WORD_TIMESTAMPS", true) && Files.exists(cli()) && Files.exists(model());
    }

    /** Returns timed script words (seconds from the start of this wav), or null when timing is unavailable. */
    public static List<Word> time(Path wav, String narration, double duration) {
        if (!enabled()) return null;
        Path base = wav.resolveSibling(wav.getFileName().toString().replace(".wav", "") + "_words");
        Path wav16 = wav.resolveSibling(wav.getFileName().toString().replace(".wav", "") + "_16k.wav");
        try {
            Ffmpeg.run(wav.getParent(), List.of("-i", wav.toString(), "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le", wav16.toString()));
            Proc.Result r = Proc.run(List.of(cli().toString(), "-m", model().toString(), "-f", wav16.toString(),
                    "-t", String.valueOf(Math.max(1, Runtime.getRuntime().availableProcessors())),
                    "-l", Config.get().str("LANGUAGE", "en"), "-ml", "1", "-sow", "-oj", "-np", "-of", base.toString()),
                    cli().getParent(), Duration.ofMinutes(10));
            Path json = Path.of(base + ".json");
            if (!r.ok() || !Files.exists(json)) {
                Log.warn("captions", "whisper failed, using estimated timing");
                return null;
            }
            List<Word> heard = new ArrayList<>();
            for (JsonNode seg : Json.read(json).path("transcription")) {
                String n = norm(seg.path("text").asText());
                if (n.isEmpty()) continue;
                heard.add(new Word(n, seg.path("offsets").path("from").asDouble() / 1000.0,
                        seg.path("offsets").path("to").asDouble() / 1000.0));
            }
            Files.deleteIfExists(json);
            return align(narration, heard, duration);
        } catch (Exception e) {
            Log.warn("captions", "word timing failed: " + e.getMessage());
            return null;
        } finally {
            wav16.toFile().delete();
        }
    }

    static String norm(String s) { return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""); }

    static boolean same(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;
        return Math.min(a.length(), b.length()) >= 4 && (a.startsWith(b) || b.startsWith(a));
    }

    /** Greedy alignment with a small look-ahead; unmatched words are interpolated between matched neighbours. */
    public static List<Word> align(String narration, List<Word> heard, double duration) {
        String[] words = narration.strip().split("\\s+");
        double[] s = new double[words.length], e = new double[words.length];
        boolean[] known = new boolean[words.length];
        int j = 0, matched = 0;
        for (int i = 0; i < words.length; i++) {
            String n = norm(words[i]);
            for (int k = j; k < Math.min(heard.size(), j + 4); k++) {
                if (same(n, norm(heard.get(k).text()))) {
                    s[i] = heard.get(k).start();
                    e[i] = heard.get(k).end();
                    known[i] = true;
                    j = k + 1;
                    matched++;
                    break;
                }
            }
        }
        if (matched < Math.max(1, words.length / 3)) return null;

        int i = 0;
        while (i < words.length) {
            if (known[i]) { i++; continue; }
            int from = i;
            while (i < words.length && !known[i]) i++;
            double lo = from == 0 ? 0 : e[from - 1];
            double hi = i == words.length ? duration : s[i];
            if (hi < lo) hi = lo;
            double weight = 0;
            for (int k = from; k < i; k++) weight += words[k].length() + 1;
            double t = lo;
            for (int k = from; k < i; k++) {
                double d = (hi - lo) * (words[k].length() + 1) / weight;
                s[k] = t;
                e[k] = t + d;
                t += d;
            }
        }
        List<Word> out = new ArrayList<>();
        double prevEnd = 0;
        for (int k = 0; k < words.length; k++) {
            double start = Math.max(s[k], prevEnd);
            double end = Math.max(e[k], start + 0.05);
            out.add(new Word(words[k], start, end));
            prevEnd = end;
        }
        return out;
    }

    public static ArrayNode toJson(List<Word> words) {
        ArrayNode a = Json.array();
        for (Word w : words) a.addObject().put("w", w.text()).put("s", Math.round(w.start() * 1000) / 1000.0)
                .put("e", Math.round(w.end() * 1000) / 1000.0);
        return a;
    }

    public static List<Word> fromJson(JsonNode a) {
        if (a == null || !a.isArray() || a.isEmpty()) return null;
        List<Word> out = new ArrayList<>();
        a.forEach(w -> out.add(new Word(w.path("w").asText(), w.path("s").asDouble(), w.path("e").asDouble())));
        return out;
    }
}
