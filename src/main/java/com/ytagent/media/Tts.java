package com.ytagent.media;

import com.ytagent.Config;
import com.ytagent.util.Log;
import com.ytagent.util.Proc;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Free text-to-speech in many languages. English, best first:
 * kokoro (Kokoro-82M via sherpa-onnx, very natural) -> piper (neural) -> sapi (built-in Windows voice).
 */
public final class Tts {
    /** Speaker ids of the English voices in kokoro-multi-lang-v1_0 (voices.bin order). */
    static final List<String> KOKORO_VOICES = List.of(
            "af_alloy", "af_aoede", "af_bella", "af_heart", "af_jessica", "af_kore", "af_nicole", "af_nova",
            "af_river", "af_sarah", "af_sky", "am_adam", "am_echo", "am_eric", "am_fenrir", "am_liam",
            "am_michael", "am_onyx", "am_puck", "am_santa", "bf_alice", "bf_emma", "bf_isabella", "bf_lily",
            "bm_daniel", "bm_fable", "bm_george", "bm_lewis");
    private static Path kokoroExe;

    private Tts() {}

    /** English engine (kept for backwards compatibility). */
    public static String engine() { return engine(Lang.of("en")); }

    /**
     * Engine per language. TTS_ENGINE_<CODE> pins one (kokoro|piper|gemini|sapi). Otherwise:
     * English uses TTS_ENGINE (kokoro default); other languages use Gemini when a key is set
     * (TTS_INDIC_ENGINE=auto|gemini|piper), else an offline Piper voice if one exists.
     */
    public static String engine(Lang lang) {
        Config c = Config.get();
        String pinned = c.str("TTS_ENGINE_" + lang.code().toUpperCase(Locale.ROOT), "").toLowerCase(Locale.ROOT);
        String engine;
        if (!pinned.isEmpty()) {
            engine = pinned;
        } else if (lang.code().equals("en")) {
            engine = c.str("TTS_ENGINE", "kokoro").toLowerCase(Locale.ROOT);
        } else {
            String pref = c.str("TTS_INDIC_ENGINE", "auto").toLowerCase(Locale.ROOT);
            boolean piperOk = Files.exists(piperVoice(lang));
            engine = pref.equals("piper") && piperOk ? "piper"
                    : GeminiTts.available() ? "gemini" : piperOk ? "piper" : "none";
        }
        if (engine.equals("kokoro") && !(lang.code().equals("en") && kokoroAvailable())) engine = "piper";
        if (engine.equals("gemini") && !GeminiTts.available()) engine = "piper";
        if (engine.equals("piper") && !(Files.exists(piperExe()) && Files.exists(piperVoice(lang)))) {
            engine = lang.code().equals("en") ? "sapi" : GeminiTts.available() ? "gemini" : "none";
        }
        return engine;
    }

    public static String describe() { return describe(Lang.of("en")); }

    public static String describe(Lang lang) {
        Config c = Config.get();
        return switch (engine(lang)) {
            case "kokoro" -> "kokoro (" + c.str("KOKORO_VOICE", "am_michael") + ")";
            case "piper" -> "piper (" + piperVoice(lang).getFileName().toString().replace(".onnx", "") + ")";
            case "gemini" -> "gemini (" + c.str("GEMINI_TTS_VOICE_" + lang.code().toUpperCase(Locale.ROOT),
                    c.str("GEMINI_TTS_VOICE", "Charon")) + ")";
            case "none" -> "no voice for " + lang.name() + " (add GEMINI_API_KEY)";
            default -> "sapi (Windows voice)";
        };
    }

    static Path piperExe() { return Config.get().path("PIPER_PATH", "tools/piper/piper.exe"); }

    static Path piperVoice() { return Config.get().path("PIPER_VOICE", "tools/piper/voices/en_US-ryan-high.onnx"); }

    static Path piperVoice(Lang lang) {
        if (lang.code().equals("en")) return piperVoice();
        Config c = Config.get();
        String pinned = c.str("PIPER_VOICE_" + lang.code().toUpperCase(Locale.ROOT), "");
        if (!pinned.isEmpty()) return c.root.resolve(pinned);
        return c.root.resolve("tools/piper/voices/" + (lang.piperVoice().isEmpty() ? "none" : lang.piperVoice()) + ".onnx");
    }

    static Path kokoroDir() { return Config.get().path("KOKORO_DIR", "tools/kokoro/kokoro-multi-lang-v1_0"); }

    static synchronized Path kokoroExe() {
        if (kokoroExe == null) {
            Path sherpa = Config.get().path("SHERPA_DIR", "tools/sherpa");
            if (!Files.isDirectory(sherpa)) return null;
            try (Stream<Path> s = Files.walk(sherpa, 4)) {
                kokoroExe = s.filter(p -> p.getFileName().toString().equals("sherpa-onnx-offline-tts.exe")).findFirst().orElse(null);
            } catch (IOException e) {
                return null;
            }
        }
        return kokoroExe;
    }

    static boolean kokoroAvailable() {
        return kokoroExe() != null && Files.exists(kokoroDir().resolve("model.onnx"));
    }

    static int kokoroSid() {
        Config c = Config.get();
        String sid = c.str("KOKORO_SID", "");
        if (!sid.isEmpty()) return Integer.parseInt(sid);
        int idx = KOKORO_VOICES.indexOf(c.str("KOKORO_VOICE", "am_michael"));
        return idx < 0 ? KOKORO_VOICES.indexOf("am_michael") : idx;
    }

    public static void synthesize(String text, Path wav) { synthesize(text, wav, Lang.of("en")); }

    public static void synthesize(String text, Path wav, Lang lang) { synthesize(text, wav, lang, null); }

    /**
     * A character's voice: a named Kokoro voice (English), a Gemini voice (other languages) and a pitch
     * factor (&gt;1 = younger/higher) that also separates characters when only one offline voice exists.
     */
    public record Voice(String kokoro, String gemini, double pitch) {}

    public static void synthesize(String text, Path wav, Lang lang, Voice voice) {
        try {
            Files.createDirectories(wav.getParent());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String clean = clean(text);
        switch (engine(lang)) {
            case "kokoro" -> kokoro(clean, wav, voice == null ? kokoroSid() : sidOf(voice.kokoro()));
            case "piper" -> piper(clean, wav, lang);
            case "gemini" -> gemini(clean, wav, lang, voice == null ? null : voice.gemini());
            case "none" -> throw new IllegalStateException("No voice available for " + lang.name()
                    + ". Add a free GEMINI_API_KEY to .env (Gemini TTS speaks " + lang.name() + ").");
            default -> sapi(clean, wav);
        }
        if (voice != null && Math.abs(voice.pitch() - 1) > 0.01) pitch(wav, voice.pitch());
    }

    static int sidOf(String kokoroVoice) {
        int idx = KOKORO_VOICES.indexOf(kokoroVoice);
        return idx < 0 ? kokoroSid() : idx;
    }

    /** Pitch shift without changing speed: resample up/down, then restore tempo. */
    static void pitch(Path wav, double factor) {
        Path tmp = wav.resolveSibling(wav.getFileName().toString().replace(".wav", "_p.wav"));
        int rate = 24000;
        try {
            Ffmpeg.run(wav.getParent(), List.of("-i", wav.toString(), "-af",
                    String.format(Locale.ROOT, "aresample=%d,asetrate=%d,aresample=%d,atempo=%.4f",
                            rate, Math.round(rate * factor), rate, 1.0 / factor), tmp.toString()));
            Files.move(tmp, wav, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Voices every scene. With Gemini the whole narration is one request (saves free-tier quota)
     * and is then split at natural pauses; other engines voice scene by scene.
     */
    public static void synthesizeAll(List<String> texts, List<Path> wavs, Lang lang) {
        if (engine(lang).equals("gemini") && texts.size() > 1 && Config.get().bool("GEMINI_TTS_BATCH", true)) {
            Path full = wavs.get(0).resolveSibling("narration_full.wav");
            try {
                GeminiTts.synthesize(String.join("\n\n", texts.stream().map(Tts::clean).toList()), lang, full);
                AudioSplit.split(full, texts, wavs);
                return;
            } catch (RuntimeException e) {
                Log.warn("tts", "Gemini batch voice failed, voicing scene by scene: " + e.getMessage());
            } finally {
                full.toFile().delete();
            }
        }
        for (int i = 0; i < texts.size(); i++) synthesize(texts.get(i), wavs.get(i), lang);
    }

    static String clean(String text) {
        return text.replaceAll("[*_#`~\"]", "").replaceAll("\\s+", " ").strip();
    }

    private static void gemini(String text, Path wav, Lang lang, String voiceName) {
        try {
            GeminiTts.synthesize(text, lang, wav, voiceName);
        } catch (RuntimeException e) {
            if (!Files.exists(piperVoice(lang))) throw e;
            Log.warn("tts", "Gemini TTS failed, using offline Piper voice: " + e.getMessage());
            piper(text, wav, lang);
        }
    }

    private static void kokoro(String text, Path wav, int sid) {
        Config c = Config.get();
        Path dir = kokoroDir();
        double speed = Math.max(0.6, Math.min(1.6, c.num("KOKORO_SPEED", 1.05)));
        Proc.Result r = Proc.run(List.of(kokoroExe().toString(),
                        "--kokoro-model=" + dir.resolve("model.onnx"),
                        "--kokoro-voices=" + dir.resolve("voices.bin"),
                        "--kokoro-tokens=" + dir.resolve("tokens.txt"),
                        "--kokoro-lexicon=" + dir.resolve(c.str("KOKORO_LEXICON", "lexicon-us-en.txt")),
                        "--kokoro-length-scale=" + String.format(java.util.Locale.ROOT, "%.3f", 1.0 / speed),
                        "--num-threads=" + (int) c.num("TTS_THREADS", Math.max(1, Runtime.getRuntime().availableProcessors())),
                        "--sid=" + sid,
                        "--output-filename=" + wav,
                        text),
                kokoroExe().getParent(), null, Map.of(), Duration.ofMinutes(10));
        if (!r.ok() || !Files.exists(wav)) {
            Log.warn("tts", "Kokoro failed, falling back to Piper: " + (r.stderr() + r.stdout()).strip()
                    .lines().reduce((a, b) -> b).orElse(""));
            if (Files.exists(piperExe())) piper(text, wav, Lang.of("en"));
            else sapi(text, wav);
        }
    }

    private static void piper(String text, Path wav, Lang lang) {
        Config c = Config.get();
        Proc.Result r = Proc.run(List.of(piperExe().toString(), "--model", piperVoice(lang).toString(),
                        "--length_scale", c.str("PIPER_LENGTH_SCALE", "0.92"),
                        "--sentence_silence", "0.15", "--output_file", wav.toString()),
                piperExe().getParent(), text, Map.of(), Duration.ofMinutes(5));
        if (!r.ok() || !Files.exists(wav)) {
            if (!lang.code().equals("en")) {
                throw new IllegalStateException("Piper " + lang.name() + " voice failed: " + r.stderr().strip());
            }
            Log.warn("tts", "Piper failed, falling back to Windows voice: " + r.stderr().strip());
            sapi(text, wav);
        }
    }

    private static void sapi(String text, Path wav) {
        Path txt = wav.resolveSibling(wav.getFileName() + ".txt");
        try {
            Files.writeString(txt, text);
            String voice = Config.get().str("SAPI_VOICE", "");
            String script = "Add-Type -AssemblyName System.Speech;"
                    + "$s = New-Object System.Speech.Synthesis.SpeechSynthesizer;"
                    + (voice.isEmpty() ? "" : "$s.SelectVoice('" + voice.replace("'", "") + "');")
                    + "$s.Rate = 1;"
                    + "$s.SetOutputToWaveFile('" + wav.toString().replace("'", "''") + "');"
                    + "$s.Speak([IO.File]::ReadAllText('" + txt.toString().replace("'", "''") + "'));"
                    + "$s.Dispose()";
            Proc.check(List.of("powershell", "-NoProfile", "-NonInteractive", "-Command", script), null, Duration.ofMinutes(5));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            txt.toFile().delete();
        }
    }
}
