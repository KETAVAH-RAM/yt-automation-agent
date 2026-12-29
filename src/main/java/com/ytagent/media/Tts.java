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
import java.util.Map;
import java.util.stream.Stream;

/**
 * Free offline text-to-speech, best first:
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

    public static String engine() {
        String engine = Config.get().str("TTS_ENGINE", "kokoro").toLowerCase();
        if (engine.equals("kokoro") && !kokoroAvailable()) engine = "piper";
        if (engine.equals("piper") && !(Files.exists(piperExe()) && Files.exists(piperVoice()))) engine = "sapi";
        return engine;
    }

    public static String describe() {
        return switch (engine()) {
            case "kokoro" -> "kokoro (" + Config.get().str("KOKORO_VOICE", "am_michael") + ")";
            case "piper" -> "piper";
            default -> "sapi (Windows voice)";
        };
    }

    static Path piperExe() { return Config.get().path("PIPER_PATH", "tools/piper/piper.exe"); }

    static Path piperVoice() { return Config.get().path("PIPER_VOICE", "tools/piper/voices/en_US-ryan-high.onnx"); }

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

    public static void synthesize(String text, Path wav) {
        try {
            Files.createDirectories(wav.getParent());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String clean = text.replaceAll("[*_#`~\"]", "").replaceAll("\\s+", " ").strip();
        switch (engine()) {
            case "kokoro" -> kokoro(clean, wav);
            case "piper" -> piper(clean, wav);
            default -> sapi(clean, wav);
        }
    }

    private static void kokoro(String text, Path wav) {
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
                        "--sid=" + kokoroSid(),
                        "--output-filename=" + wav,
                        text),
                kokoroExe().getParent(), null, Map.of(), Duration.ofMinutes(10));
        if (!r.ok() || !Files.exists(wav)) {
            Log.warn("tts", "Kokoro failed, falling back to Piper: " + (r.stderr() + r.stdout()).strip()
                    .lines().reduce((a, b) -> b).orElse(""));
            if (Files.exists(piperExe())) piper(text, wav);
            else sapi(text, wav);
        }
    }

    private static void piper(String text, Path wav) {
        Config c = Config.get();
        Proc.Result r = Proc.run(List.of(piperExe().toString(), "--model", piperVoice().toString(),
                        "--length_scale", c.str("PIPER_LENGTH_SCALE", "0.92"),
                        "--sentence_silence", "0.15", "--output_file", wav.toString()),
                piperExe().getParent(), text, Map.of(), Duration.ofMinutes(5));
        if (!r.ok() || !Files.exists(wav)) {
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
