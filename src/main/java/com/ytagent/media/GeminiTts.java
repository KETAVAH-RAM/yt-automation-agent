package com.ytagent.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.util.Http;
import com.ytagent.util.Json;
import com.ytagent.util.Log;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Gemini text-to-speech (free tier of the Gemini API, ~24+ languages incl. Hindi, Telugu, Punjabi). */
public final class GeminiTts {
    private static final String BASE = "https://generativelanguage.googleapis.com/v1beta/";
    private static final Pattern RATE = Pattern.compile("rate=(\\d+)");
    private static volatile String model;

    private GeminiTts() {}

    public static boolean available() { return !Config.get().str("GEMINI_API_KEY", "").isEmpty(); }

    static Map<String, String> auth() { return Map.of("x-goog-api-key", Config.get().str("GEMINI_API_KEY", "")); }

    /** GEMINI_TTS_MODEL, or the newest "flash" TTS model this key can see. */
    static synchronized String model() {
        String pinned = Config.get().str("GEMINI_TTS_MODEL", "");
        if (!pinned.isEmpty()) return pinned;
        if (model == null) {
            List<String> tts = new ArrayList<>();
            for (JsonNode m : Http.getJson(BASE + "models?pageSize=1000", auth()).path("models")) {
                String name = m.path("name").asText().replace("models/", "");
                if (name.contains("tts")) tts.add(name);
            }
            if (tts.isEmpty()) throw new IllegalStateException("No Gemini TTS model is available for this API key");
            tts.sort(Comparator.comparing((String n) -> !n.contains("flash") || n.contains("lite"))
                    .thenComparing(Comparator.reverseOrder()));
            model = tts.get(0);
            Log.info("tts", "Gemini TTS model: " + model);
        }
        return model;
    }

    public static void synthesize(String text, Lang lang, Path wav) { synthesize(text, lang, wav, null); }

    public static void synthesize(String text, Lang lang, Path wav, String voiceName) {
        Config c = Config.get();
        String style = c.str("GEMINI_TTS_STYLE", "Read this aloud in natural, fluent " + lang.name()
                + " like an energetic, warm YouTube narrator");
        String voice = voiceName != null && !voiceName.isBlank() ? voiceName
                : c.str("GEMINI_TTS_VOICE_" + lang.code().toUpperCase(), c.str("GEMINI_TTS_VOICE", "Charon"));
        String url = BASE + "models/" + model() + ":generateContent";

        JsonNode resp = null;
        RuntimeException last = null;
        // Request shapes differ between API revisions; try the documented ones in order.
        for (int shape = 0; shape < 3 && resp == null; shape++) {
            try {
                resp = Http.postJson(url, auth(), body(style + ":\n" + text, lang, voice, shape), Duration.ofMinutes(5));
            } catch (Http.HttpException e) {
                last = e;
                if (e.status != 400) throw e;
            }
        }
        if (resp == null) throw last;
        for (JsonNode part : resp.path("candidates").path(0).path("content").path("parts")) {
            JsonNode data = part.path("inlineData");
            if (data.isMissingNode()) data = part.path("inline_data");
            if (data.path("data").asText().isEmpty()) continue;
            byte[] bytes = Base64.getDecoder().decode(data.path("data").asText());
            write(bytes, data.path("mimeType").asText(data.path("mime_type").asText("")), wav);
            return;
        }
        throw new IllegalStateException("Gemini TTS returned no audio (" + resp.path("candidates").path(0).path("finishReason").asText("?") + ")");
    }

    public static ObjectNode body(String text, Lang lang, String voice, int shape) {
        ObjectNode b = Json.object();
        b.putArray("contents").addObject().put("role", "user").putArray("parts").addObject().put("text", text);
        ObjectNode gen = b.putObject("generationConfig");
        gen.putArray("responseModalities").add("AUDIO");
        ObjectNode speech = gen.putObject("speechConfig");
        if (shape == 0) speech.put("languageCode", lang.bcp47());
        if (shape == 2) speech.putObject("voiceConfig").put("voice", voice);
        else speech.putObject("voiceConfig").putObject("prebuiltVoiceConfig").put("voiceName", voice);
        return b;
    }

    /** Writes WAV as-is, or wraps raw 16-bit PCM (audio/L16;rate=24000) in a WAV header. */
    static void write(byte[] audio, String mime, Path wav) {
        try {
            Files.createDirectories(wav.getParent());
            boolean riff = audio.length > 4 && audio[0] == 'R' && audio[1] == 'I' && audio[2] == 'F' && audio[3] == 'F';
            if (riff || mime.contains("wav")) {
                Files.write(wav, audio);
                return;
            }
            Matcher m = RATE.matcher(mime);
            Files.write(wav, wavHeader(audio, m.find() ? Integer.parseInt(m.group(1)) : 24000, 1));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static byte[] wavHeader(byte[] pcm, int rate, int channels) {
        ByteBuffer b = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(36 + pcm.length).put("WAVE".getBytes())
                .put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) channels)
                .putInt(rate).putInt(rate * channels * 2).putShort((short) (channels * 2)).putShort((short) 16)
                .put("data".getBytes()).putInt(pcm.length).put(pcm);
        return b.array();
    }
}
