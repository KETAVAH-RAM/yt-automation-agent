package com.ytagent.media;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MotionTest {
    @Test
    void parsesPublicMediaLinkAndClampsClipLength() {
        assertEquals("https://media.pollinations.ai/abc",
                AiImages.linkUrl("<https://media.pollinations.ai/abc>; rel=\"enclosure\""));
        assertEquals(1, AiVideo.clipSeconds(0.4));
        assertEquals(3, AiVideo.clipSeconds(2.1));
        assertEquals(10, AiVideo.clipSeconds(42));
    }
}