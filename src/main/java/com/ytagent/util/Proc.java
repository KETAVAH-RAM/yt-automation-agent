package com.ytagent.util;

import com.ytagent.Config;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Runs external tools (ffmpeg, claude, piper, yt-dlp) with output capture and a timeout. */
public final class Proc {
    public record Result(int exitCode, String stdout, String stderr) {
        public boolean ok() { return exitCode == 0; }
    }

    private Proc() {}

    public static Result run(List<String> cmd, Path cwd, String stdin, Map<String, String> env, Duration timeout) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (cwd != null) pb.directory(cwd.toFile());
            Path tmp = Config.get().tmpDir();
            Files.createDirectories(tmp);
            // C: may be full; keep child temp files on the project drive.
            pb.environment().put("TEMP", tmp.toString());
            pb.environment().put("TMP", tmp.toString());
            if (env != null) pb.environment().putAll(env);
            Process p = pb.start();
            CompletableFuture<String> out = drain(p.getInputStream());
            CompletableFuture<String> err = drain(p.getErrorStream());
            try (OutputStream os = p.getOutputStream()) {
                if (stdin != null) os.write(stdin.getBytes(StandardCharsets.UTF_8));
            }
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                throw new IllegalStateException("Timed out after " + timeout + ": " + cmd.get(0));
            }
            return new Result(p.exitValue(), out.join(), err.join());
        } catch (IOException e) {
            throw new IllegalStateException("Cannot run " + cmd.get(0) + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
    }

    public static Result run(List<String> cmd, Path cwd, Duration timeout) {
        return run(cmd, cwd, null, null, timeout);
    }

    public static Result check(List<String> cmd, Path cwd, Duration timeout) {
        Result r = run(cmd, cwd, timeout);
        if (!r.ok()) {
            String tail = r.stderr().length() > 2000 ? r.stderr().substring(r.stderr().length() - 2000) : r.stderr();
            throw new IllegalStateException(Path.of(cmd.get(0)).getFileName() + " failed (" + r.exitCode() + "):\n" + tail);
        }
        return r;
    }

    private static CompletableFuture<String> drain(InputStream in) {
        return CompletableFuture.supplyAsync(() -> {
            try (in) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "";
            }
        });
    }
}
