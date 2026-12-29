package com.ytagent.claude;

import com.fasterxml.jackson.databind.JsonNode;
import com.ytagent.Config;
import com.ytagent.util.Json;
import com.ytagent.util.Proc;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Talks to Claude through the Claude Code CLI in headless mode ({@code claude -p}).
 * Authentication comes from your Claude Pro/Max login (claude-login.cmd) or
 * CLAUDE_CODE_OAUTH_TOKEN from {@code claude setup-token}, so no paid API key is needed.
 */
public final class Claude {
    private static final String WEB_TOOLS = "WebSearch,WebFetch";

    private Claude() {}

    public static Path cli() {
        Config c = Config.get();
        String configured = c.str("CLAUDE_CLI", "");
        if (!configured.isEmpty()) return c.root.resolve(configured);
        return c.root.resolve("tools/claude/claude.exe");
    }

    public static Map<String, String> env() {
        Config c = Config.get();
        Map<String, String> env = new HashMap<>();
        env.put("CLAUDE_CONFIG_DIR", c.path("CLAUDE_CONFIG_DIR", ".claude-home").toString());
        String token = c.str("CLAUDE_CODE_OAUTH_TOKEN", "");
        if (!token.isEmpty()) env.put("CLAUDE_CODE_OAUTH_TOKEN", token);
        env.put("DISABLE_AUTOUPDATER", "1");
        return env;
    }

    public static String ask(String prompt, String system, boolean web, int maxTurns) {
        Config c = Config.get();
        Path work = c.dataDir().resolve("claude-work");
        Path systemFile = c.tmpDir().resolve("system-" + UUID.randomUUID() + ".txt");
        try {
            Files.createDirectories(work);
            Files.createDirectories(systemFile.getParent());
            Files.writeString(systemFile, system);

            // Only web research tools are ever exposed: Claude cannot run commands or touch files.
            List<String> cmd = new ArrayList<>(List.of(cli().toString(), "-p",
                    "--output-format", "json",
                    "--no-session-persistence",
                    "--max-turns", String.valueOf(maxTurns),
                    "--system-prompt-file", systemFile.toString(),
                    "--tools", web ? WEB_TOOLS : "\"\""));
            if (web) cmd.addAll(List.of("--allowedTools", WEB_TOOLS));
            String model = c.str("CLAUDE_MODEL", "");
            if (!model.isEmpty()) cmd.addAll(List.of("--model", model));

            int minutes = (int) c.num("CLAUDE_TIMEOUT_MINUTES", 10);
            Proc.Result r = Proc.run(cmd, work, prompt, env(), Duration.ofMinutes(minutes));
            return parseResult(r);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            try { Files.deleteIfExists(systemFile); } catch (IOException ignored) { }
        }
    }

    public static String parseResult(Proc.Result r) {
        String out = r.stdout().strip();
        JsonNode node = null;
        for (String candidate : new String[]{out, out.substring(out.lastIndexOf('\n') + 1)}) {
            try {
                node = Json.parse(candidate);
                break;
            } catch (RuntimeException ignored) {
                // try last line
            }
        }
        if (node == null || !node.has("result")) {
            throw new ClaudeException("Claude CLI failed (exit " + r.exitCode() + "). "
                    + "Run claude-login.cmd, then `yt.cmd check`.\n" + tail(r.stderr() + "\n" + out));
        }
        if (node.path("is_error").asBoolean(false)) {
            String hint = "no_credential".equals(node.path("api_error").asText())
                    ? " -> run claude-login.cmd (or set CLAUDE_CODE_OAUTH_TOKEN in .env)" : "";
            throw new ClaudeException("Claude error: " + node.path("result").asText() + hint);
        }
        String result = node.path("result").asText("");
        if (result.isBlank()) throw new ClaudeException("Empty reply from Claude");
        return result;
    }

    private static String tail(String s) {
        return s.length() > 1500 ? s.substring(s.length() - 1500) : s;
    }

    public static class ClaudeException extends RuntimeException {
        public ClaudeException(String message) { super(message); }
    }
}
