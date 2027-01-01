package com.ytagent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.media.Thumbnail;
import com.ytagent.store.Store;
import com.ytagent.util.Json;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowTest {

    @Test
    void jsonWriteRetriesWhileAReaderBrieflyHoldsTheFile() throws Exception {
        Path dir = Files.createTempDirectory(Config.get().tmpDir(), "json");
        Path f = dir.resolve("video.json");
        Json.write(f, Json.object().put("a", 1));
        InputStream open = Files.newInputStream(f);
        open.read();
        Thread reader = new Thread(() -> {
            try {
                Thread.sleep(400);
                open.close();
            } catch (Exception ignored) {
                // test helper
            }
        });
        reader.start();
        Json.write(f, Json.object().put("a", 2));
        reader.join();
        assertEquals(2, Json.read(f).path("a").asInt());
    }

    @Test
    void oneSharedVideoObjectAndServerSideStatusRules() throws Exception {
        Path run = Store.newRun("workflow-test");
        Store.Video v = Store.Video.create(run, "short", Json.object().put("title", "t"));
        assertSame(v, Store.find(v.id()), "all threads must share one instance");

        // generating: cannot approve, reject or upload; revise is queued only from allowed states
        assertThrows(IllegalStateException.class, () -> Pipeline.approve(v.id(), "private"));
        assertThrows(IllegalStateException.class, () -> Pipeline.reject(v.id(), "x"));
        assertThrows(IllegalStateException.class, () -> Pipeline.upload(v.id(), "private"));
        assertThrows(IllegalStateException.class, () -> Pipeline.queueRevision(v.id()));

        // a crash leaves it "generating": recovery makes it revisable again
        Pipeline.recoverInterrupted();
        assertEquals("failed", v.status());
        assertTrue(v.snapshot().path("error").asText().contains("Interrupted"));

        v.setStatus("uploading", "x");
        Pipeline.recoverInterrupted();
        assertEquals("approved", v.status());

        // an uploaded video can never be uploaded twice
        synchronized (v) {
            ((ObjectNode) v.data()).put("youtube_id", "abc");
        }
        assertThrows(IllegalStateException.class, () -> Pipeline.upload(v.id(), "private"));
        deleteTree(run);
    }

    private static void deleteTree(Path dir) throws java.io.IOException {
        try (var s = Files.walk(dir)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    @Test
    void blankThumbnailTextDoesNotCrash() throws Exception {
        Path out = Files.createTempFile(Config.get().tmpDir(), "thumb", ".jpg");
        Thumbnail.render(null, "   ", out, true);
        assertTrue(Files.size(out) > 1000);
    }
}
