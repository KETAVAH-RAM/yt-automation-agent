package com.ytagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.ytagent.media.Captions;
import com.ytagent.media.Cast;
import com.ytagent.media.WordTimer;
import com.ytagent.util.Json;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoryTest {
    private static final JsonNode CHARS = Json.parse("""
            [{"name":"Mom Apple","gender":"female","age":"adult","look":"red apple head, beige cardigan"},
             {"name":"Carrot","gender":"male","age":"child","look":"carrot head, blue hoodie"},
             {"name":"Strawberry","gender":"female","age":"teen","look":"strawberry head, white hoodie"}]""");

    @Test
    void everyCharacterGetsADistinctStableVoiceAndColor() {
        Cast cast = new Cast(CHARS);
        assertEquals("af_heart", cast.voice("Mom Apple").kokoro());
        assertEquals("am_michael", cast.voice("Carrot").kokoro());
        assertNotEquals(cast.voice("Mom Apple").kokoro(), cast.voice("Strawberry").kokoro());
        assertTrue(cast.voice("Carrot").pitch() > 1.15, "children sound younger");
        // "Mom" matches "Mom Apple"; unknown speakers get no voice (default narrator)
        assertEquals(cast.voice("Mom Apple"), cast.voice("mom"));
        assertEquals(null, cast.voice("Banana"));
        assertNotEquals(cast.color("Mom Apple"), cast.color("Carrot"));
        assertEquals(cast.voice("Carrot"), new Cast(CHARS).voice("Carrot"));
    }

    @Test
    void imagePromptsRepeatTheFixedLookOfVisibleCharacters() {
        Cast cast = new Cast(CHARS);
        String looks = cast.looks(Json.parse("[\"Mom Apple\",\"Carrot\"]"), "Mom Apple");
        assertEquals("Mom Apple: red apple head, beige cardigan; Carrot: carrot head, blue hoodie", looks);
        assertEquals("Strawberry: strawberry head, white hoodie", cast.looks(Json.array(), "Strawberry"));
    }

    @Test
    void wordCaptionsShowOneColoredWordAtATimeUntilTheNextStarts() {
        Config.Format f = new Config.Format("story", 1080, 1920, 40, 60, "14-24", "portrait");
        List<WordTimer.Word> words = List.of(new WordTimer.Word("why?", 0.2, 0.6), new WordTimer.Word("now", 0.9, 1.2));
        String ass = Captions.buildWords(List.of(new Captions.Scene("why? now", "", 5, 1.3, 1.5, words)),
                List.of("&H0033E5FF&"), f, "Arial");
        List<String> ev = Arrays.stream(ass.split("\n")).filter(l -> l.startsWith("Dialogue")).toList();
        assertEquals(2, ev.size());
        assertTrue(ev.get(0).startsWith("Dialogue: 0,0:00:05.20,0:00:05.90,Word"));
        assertTrue(ev.get(0).endsWith("{\\c&H0033E5FF&}WHY?"));
        assertTrue(ev.get(1).startsWith("Dialogue: 0,0:00:05.90,0:00:06.50,Word"));
        assertNotNull(Config.get().format("story"));
        assertTrue(Config.get().format("story").isShort());
    }
}
