package com.ytagent;

import com.ytagent.ai.Ai;
import com.ytagent.claude.Claude;
import com.ytagent.media.Captions;
import com.ytagent.media.WordTimer;
import com.ytagent.util.Json;
import com.ytagent.util.Proc;
import com.ytagent.youtube.YouTubeData;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreTest {

    @Test
    void extractsJsonFromFencedOrChattyReplies() {
        assertEquals(3, Json.extract("```json\n{\"a\":3}\n```").path("a").asInt());
        assertEquals("x", Json.extract("Sure! Here it is: {\"t\":\"x\"} Hope that helps.").path("t").asText());
        assertEquals(2, Json.extract("[1, 2]").size());
        assertThrows(IllegalArgumentException.class, () -> Json.extract("no json here"));
    }

    @Test
    void parsesClaudeCliResultAndSurfacesLoginErrors() {
        String ok = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"hello\"}";
        assertEquals("hello", Claude.parseResult(new Proc.Result(0, ok, "")));

        String noLogin = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,"
                + "\"api_error\":\"no_credential\",\"result\":\"Not logged in\"}";
        Claude.ClaudeException e = assertThrows(Claude.ClaudeException.class,
                () -> Claude.parseResult(new Proc.Result(1, noLogin, "")));
        assertTrue(e.getMessage().contains("claude-login.cmd"));
        assertThrows(Claude.ClaudeException.class, () -> Claude.parseResult(new Proc.Result(1, "", "boom")));
    }

    @Test
    void captionChunksCoverTheSpeechExactly() {
        List<Captions.Chunk> chunks = Captions.chunks("Most people fail at habits because they start too big.", 10, 4, 3);
        assertEquals(10.0, chunks.get(0).start(), 1e-9);
        assertEquals(14.0, chunks.get(chunks.size() - 1).end(), 1e-9);
        for (int i = 1; i < chunks.size(); i++) assertEquals(chunks.get(i - 1).end(), chunks.get(i).start(), 1e-9);
        assertTrue(chunks.stream().allMatch(c -> c.text().split(" ").length <= 3));
    }

    @Test
    void assEventsEscapeOverrideBraces() {
        Config.Format f = new Config.Format("short", 1080, 1920, 30, 58, "5-8", "portrait");
        String ass = Captions.build(List.of(new Captions.Scene("Hi {there}", "", 0, 1, 1.3)), f, false);
        assertTrue(ass.contains("HI (THERE)"));
        assertTrue(ass.contains("Dialogue: 0,0:00:00.00,0:00:01.00,Caption"));
    }

    @Test
    void karaokeHighlightsEachWordInTurnAndPopsTheChunkIn() {
        Config.Format f = new Config.Format("short", 1080, 1920, 30, 58, "5-8", "portrait");
        String ass = Captions.build(List.of(new Captions.Scene("one two", "", 0, 1, 1.3)), f, true);
        List<String> events = ass.lines().filter(l -> l.startsWith("Dialogue")).toList();
        assertEquals(2, events.size());
        assertTrue(events.get(0).contains("\\t(0,110,") && events.get(0).contains("{\\c&H0000E5FF&}ONE{\\c&H00FFFFFF&} TWO"));
        assertTrue(events.get(1).contains("ONE {\\c&H0000E5FF&}TWO{\\c&H00FFFFFF&}"));
        assertTrue(events.get(1).endsWith(",,ONE {\\c&H0000E5FF&}TWO{\\c&H00FFFFFF&}"));
    }

    @Test
    void hardwareTiersAndModelPicksScaleWithGpuAndRam() {
        var cpuOnly8 = new Hardware.Specs("pc", 4, 8 * 1024, List.of(), "libx264", false, List.of());
        var rtx3060 = new Hardware.Specs("pc", 8, 8 * 1024, List.of(new Hardware.Gpu("NVIDIA GeForce RTX 3060", "nvidia", 12288)),
                "h264_nvenc", true, List.of("qwen2.5:7b", "qwen2.5:14b", "nomic-embed-text"));
        var rtx4090 = new Hardware.Specs("pc", 16, 64 * 1024, List.of(new Hardware.Gpu("NVIDIA GeForce RTX 4090", "nvidia", 24576)),
                "h264_nvenc", true, List.of("llama3.1:8b"));
        var intelIgpu16 = new Hardware.Specs("pc", 8, 16 * 1024, List.of(new Hardware.Gpu("Intel(R) UHD Graphics", "intel", 1024)),
                "h264_qsv", false, List.of());

        assertEquals("low", Hardware.tier(cpuOnly8));
        assertEquals("high", Hardware.tier(rtx3060));
        assertEquals("ultra", Hardware.tier(rtx4090));
        assertEquals("mid", Hardware.tier(intelIgpu16));

        assertEquals("qwen2.5:3b", Hardware.profile(cpuOnly8, "low").get("OLLAMA_MODEL"));
        assertEquals("2", Hardware.profile(cpuOnly8, "low").get("SCRIPT_PASSES"));
        assertEquals("qwen2.5:14b", Hardware.profile(rtx3060, "high").get("OLLAMA_MODEL"));
        assertEquals("h264_nvenc", Hardware.profile(rtx3060, "high").get("VIDEO_ENCODER"));
        // falls back to an installed model instead of one that is not pulled
        assertEquals("llama3.1:8b", Hardware.profile(rtx4090, "ultra").get("OLLAMA_MODEL"));
    }

    @Test
    void autoValuesApplyOnlyWhenEnvIsBlankOrAuto() {
        Config c = Config.get();
        c.setAuto("ZZ_TEST_KEY", "from-hardware");
        assertEquals("from-hardware", c.str("ZZ_TEST_KEY", "default"));
        c.setAuto("ZZ_TEST_KEY", null);
        assertEquals("default", c.str("ZZ_TEST_KEY", "default"));
        assertEquals("data/runs/x.mp4", c.portable(c.root.resolve("data/runs/x.mp4")));
        assertEquals(c.root.resolve("data/x.jpg"), c.resolve("data/x.jpg"));
    }

    @Test
    void aiStripsReasoningBlocksAndParsesProviderChain() {
        assertEquals("{\"a\":1}", Ai.stripThinking("<think>hmm\nlong</think>\n{\"a\":1}"));
        assertTrue(Ai.chain().size() >= 1);
    }

    @Test
    void alignsWhisperTimingsOntoScriptWordsAndInterpolatesMissedOnes() {
        // whisper dropped "habits" and heard "they're" for "they"
        List<WordTimer.Word> heard = List.of(new WordTimer.Word(" Most", 0.08, 0.28), new WordTimer.Word(" people", 0.28, 0.83),
                new WordTimer.Word(" fail", 0.83, 0.98), new WordTimer.Word(" at", 0.98, 1.11),
                new WordTimer.Word(" because", 1.40, 1.62), new WordTimer.Word(" start", 1.90, 2.25));
        List<WordTimer.Word> w = WordTimer.align("Most people fail at habits because they start", heard, 2.5);
        assertEquals(8, w.size());
        assertEquals("habits", w.get(4).text());
        assertEquals(1.11, w.get(4).start(), 1e-9);
        assertEquals(1.40, w.get(4).end(), 1e-9);
        assertEquals(1.62, w.get(6).start(), 1e-9);
        for (int i = 1; i < w.size(); i++) assertTrue(w.get(i).start() >= w.get(i - 1).end() - 1e-9);
        assertEquals(null, WordTimer.align("completely different words here", heard, 2.5));
    }

    @Test
    void timedCaptionsFollowRealWordStarts() {
        Config.Format f = new Config.Format("short", 1080, 1920, 30, 58, "5-8", "portrait");
        List<WordTimer.Word> words = List.of(new WordTimer.Word("one", 0.5, 0.9), new WordTimer.Word("two", 1.2, 1.6));
        String ass = Captions.build(List.of(new Captions.Scene("one two", "", 10, 2, 2.4, words)), f, true);
        List<String> events = ass.lines().filter(l -> l.startsWith("Dialogue")).toList();
        assertTrue(events.get(0).startsWith("Dialogue: 0,0:00:10.50,0:00:11.20,Caption"));
        assertTrue(events.get(1).startsWith("Dialogue: 0,0:00:11.20,0:00:11.85,Caption"));
    }

    @Test
    void parsesEnvFilesWithQuotesAndComments() {
        Map<String, String> env = Config.parseEnv("# c\nA=1\nB=\"two words\"\nC=x #note\nD=\n");
        assertEquals("1", env.get("A"));
        assertEquals("two words", env.get("B"));
        assertEquals("x", env.get("C"));
        assertEquals("", env.get("D"));
    }

    @Test
    void parsesIsoDurationsAndVtt() {
        assertEquals(3723, YouTubeData.isoSeconds("PT1H2M3S"));
        assertEquals(59, YouTubeData.isoSeconds("PT59S"));
        String vtt = "WEBVTT\nKind: captions\n\n00:00:00.000 --> 00:00:01.000\nhello <c>world</c>\n\n"
                + "00:00:01.000 --> 00:00:02.000\nhello world\nnext line\n";
        assertEquals("hello world next line", YouTubeData.vttToText(vtt, 1000));
    }
}
