package com.ytagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.ytagent.agents.ScriptWriter;
import com.ytagent.agents.VideoGeneratorAgent;
import com.ytagent.media.AudioSplit;
import com.ytagent.media.GeminiTts;
import com.ytagent.media.Lang;
import com.ytagent.media.SongGen;
import com.ytagent.media.WordTimer;
import com.ytagent.util.Json;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultilingualTest {

    @Test
    void parsesLanguageListsInOrderWithoutDuplicates() {
        List<Lang> l = Lang.parse("te, hi,en,hi");
        assertEquals(List.of("te", "hi", "en"), l.stream().map(Lang::code).toList());
        assertEquals("Nirmala UI", Lang.of("pa").captionFont());
        assertFalse(Lang.of("te").latin());
        assertThrows(IllegalArgumentException.class, () -> Lang.parse("xx"));
    }

    @Test
    void alignsIndicWordsWhichTheOldAsciiNormalizerDropped() {
        // "మీరు ఫెయిల్ అవుతారు" with whisper hearing the first and last word
        List<WordTimer.Word> heard = List.of(new WordTimer.Word("మీరు", 0.1, 0.5), new WordTimer.Word("అవుతారు", 1.1, 1.8));
        List<WordTimer.Word> w = WordTimer.align("మీరు ఫెయిల్ అవుతారు", heard, 2.0);
        assertNotNull(w);
        assertEquals(0.1, w.get(0).start(), 1e-9);
        assertEquals(0.5, w.get(1).start(), 1e-9);
        assertEquals(1.1, w.get(2).start(), 1e-9);
    }

    @Test
    void mapsScriptWordsOntoForeignScriptTimingsByPosition() {
        // whisper heard 4 words (in another script) for a 4-word Hindi line, with a pause before the 3rd
        List<WordTimer.Word> heard = List.of(new WordTimer.Word("a", 0.2, 0.5), new WordTimer.Word("b", 0.5, 0.9),
                new WordTimer.Word("c", 1.6, 2.0), new WordTimer.Word("d", 2.0, 2.4));
        List<WordTimer.Word> w = WordTimer.positional("एक दो तीन चार", heard, 3.0);
        assertEquals(List.of(0.2, 0.5, 1.6, 2.0), w.stream().map(WordTimer.Word::start).toList());
        assertEquals(2.4, w.get(3).end(), 1e-9);
        assertEquals(null, WordTimer.positional("एक दो तीन चार पाँच छह", List.of(heard.get(0)), 3.0));
    }

    @Test
    void snapsSceneCutsToNearbyPausesAndKeepsThemOrdered() {
        double[] expected = AudioSplit.expected(new double[]{10, 10, 20}, 20);
        assertArrayEquals(new double[]{5, 10}, expected, 1e-9);
        double[] cuts = AudioSplit.snap(expected, List.of(4.6, 9.2, 15.0), 20);
        assertArrayEquals(new double[]{4.6, 9.2}, cuts, 1e-9);
        // no pause near the estimate -> keep the estimate
        assertArrayEquals(new double[]{5, 10}, AudioSplit.snap(expected, List.of(18.0), 20), 1e-9);
    }

    @Test
    void wrapsGeminiPcmAsWavAndBuildsAlternateRequestShapes() {
        byte[] wav = GeminiTts.wavHeader(new byte[]{1, 2, 3, 4}, 24000, 1);
        ByteBuffer b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals("RIFF", new String(wav, 0, 4));
        assertEquals(24000, b.getInt(24));
        assertEquals(4, b.getInt(40));
        assertEquals(48, wav.length);
        JsonNode first = GeminiTts.body("hi", Lang.of("te"), "Kore", 0);
        assertEquals("te-IN", first.path("generationConfig").path("speechConfig").path("languageCode").asText());
        assertEquals("Kore", first.at("/generationConfig/speechConfig/voiceConfig/prebuiltVoiceConfig/voiceName").asText());
        assertEquals("Kore", GeminiTts.body("hi", Lang.of("te"), "Kore", 2).at("/generationConfig/speechConfig/voiceConfig/voice").asText());
    }

    @Test
    void readsAceStepResultsAndFormatsLyrics() {
        JsonNode item = Json.parse("{\"status\":1,\"result\":\"[{\\\"file\\\":\\\"/v1/audio?path=x.wav\\\",\\\"status\\\":1}]\"}");
        assertEquals("/v1/audio?path=x.wav", SongGen.resultFile(item));
        JsonNode song = Json.parse("{\"scenes\":[{\"section\":\"Verse\",\"narration\":\"a b\\nc d\"},{\"section\":\"Chorus\",\"narration\":\"e f\"}]}");
        assertEquals("[Verse]\na b\nc d\n\n[Chorus]\ne f", ScriptWriter.lyrics(song));
    }

    @Test
    void songSectionsStartAtTheirFirstSungWordOrProportionally() {
        List<String> sections = List.of("one two", "three four");
        List<WordTimer.Word> words = List.of(new WordTimer.Word("one", 2, 3), new WordTimer.Word("two", 3, 4),
                new WordTimer.Word("three", 20, 21), new WordTimer.Word("four", 21, 22));
        assertArrayEquals(new double[]{0, 19.7}, VideoGeneratorAgent.sectionStarts(sections, words, 40), 1e-9);
        double[] est = VideoGeneratorAgent.sectionStarts(sections, null, 40);
        assertEquals(0, est[0], 1e-9);
        assertTrue(est[1] > 15 && est[1] < 25);
    }
}
