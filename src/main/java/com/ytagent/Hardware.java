package com.ytagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.media.Ffmpeg;
import com.ytagent.util.Http;
import com.ytagent.util.Json;
import com.ytagent.util.Log;
import com.ytagent.util.Proc;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Detects CPU, RAM, GPU (NVIDIA/AMD/Intel), hardware video encoders and installed Ollama models at startup,
 * picks a quality tier (low/mid/high/ultra) and applies matching defaults. Anything pinned in .env wins.
 */
public final class Hardware {
    public record Gpu(String name, String vendor, int vramMb) {
        boolean dedicated() { return !vendor.equals("intel") && !vendor.equals("other") && vramMb >= 2048; }
    }

    public record Specs(String host, int cores, long ramMb, List<Gpu> gpus, String hwEncoder,
                        boolean ollamaUp, List<String> ollamaModels) {
        public int bestVramMb() {
            return gpus.stream().filter(Gpu::dedicated).mapToInt(Gpu::vramMb).max().orElse(0);
        }
    }

    public static final List<String> TIERS = List.of("low", "mid", "high", "ultra");

    /** Ollama models best-first per tier; the first one that is installed is used. */
    static final Map<String, List<String>> MODEL_PREFS = Map.of(
            "ultra", List.of("qwen2.5:32b", "gemma3:27b", "qwen3:32b", "qwen3:30b", "qwen2.5:14b", "gemma3:12b", "qwen3:14b", "llama3.1:8b", "qwen2.5:7b"),
            "high", List.of("qwen2.5:14b", "gemma3:12b", "qwen3:14b", "qwen3:8b", "llama3.1:8b", "qwen2.5:7b", "gemma3:4b"),
            "mid", List.of("qwen2.5:7b", "llama3.1:8b", "qwen3:8b", "gemma3:4b", "qwen2.5:3b", "llama3.2:3b"),
            "low", List.of("qwen2.5:3b", "llama3.2:3b", "gemma3:4b", "qwen3:4b", "qwen2.5:7b", "llama3.2:1b"));

    private static volatile Specs current;
    private static volatile String currentTier = "unknown";
    private static volatile Map<String, String> currentProfile = Map.of();

    private Hardware() {}

    public static Specs detect() {
        int cores = Runtime.getRuntime().availableProcessors();
        long ramMb = 0;
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            ramMb = os.getTotalMemorySize() / (1024 * 1024);
        }
        List<Gpu> gpus = gpus();
        String encoder = hwEncoder(gpus);
        List<String> models = new ArrayList<>();
        boolean ollamaUp = false;
        try {
            String host = Config.get().str("OLLAMA_HOST", "http://localhost:11434").replaceAll("/+$", "");
            for (JsonNode m : Http.getJson(host + "/api/tags", null).path("models")) models.add(m.path("name").asText());
            ollamaUp = true;
        } catch (RuntimeException ignored) {
            // Ollama not installed or not running
        }
        String host = System.getenv().getOrDefault("COMPUTERNAME", "pc");
        return new Specs(host, cores, ramMb, gpus, encoder, ollamaUp, models);
    }

    /** NVIDIA via nvidia-smi (exact VRAM), everything else via the Windows display-adapter registry keys. */
    static List<Gpu> gpus() {
        List<Gpu> out = new ArrayList<>();
        try {
            Proc.Result r = Proc.run(List.of("nvidia-smi", "--query-gpu=name,memory.total", "--format=csv,noheader,nounits"),
                    null, Duration.ofSeconds(20));
            if (r.ok()) {
                for (String line : r.stdout().strip().split("\\R")) {
                    String[] p = line.split(",");
                    if (p.length == 2) out.add(new Gpu(p[0].strip(), "nvidia", Integer.parseInt(p[1].strip())));
                }
            }
        } catch (RuntimeException ignored) {
            // no NVIDIA driver
        }
        try {
            String ps = "$k='HKLM:\\SYSTEM\\ControlSet001\\Control\\Class\\{4d36e968-e325-11ce-bfc1-08002be10318}\\0*';"
                    + "@(Get-ItemProperty $k -ErrorAction SilentlyContinue | Where-Object { $_.DriverDesc } | ForEach-Object {"
                    + " $m=$_.'HardwareInformation.qwMemorySize'; if (-not $m) { $m=$_.'HardwareInformation.MemorySize'; if ($m -is [byte[]]) { $m=[BitConverter]::ToUInt32($m,0) } };"
                    + " [pscustomobject]@{name=$_.DriverDesc; mb=[int64]([int64]$m/1MB)} }) | ConvertTo-Json -Compress";
            Proc.Result r = Proc.run(List.of("powershell", "-NoProfile", "-NonInteractive", "-Command", ps), null, Duration.ofSeconds(30));
            if (r.ok() && !r.stdout().isBlank()) {
                JsonNode arr = Json.parse(r.stdout().strip());
                for (JsonNode g : arr.isArray() ? arr : Json.array().add(arr)) {
                    String name = g.path("name").asText();
                    String vendor = vendor(name);
                    if (vendor.equals("nvidia") && out.stream().anyMatch(x -> x.vendor().equals("nvidia"))) continue;
                    if (name.matches("(?i).*(citrix|vmware|virtualbox|hyper-v|basic display|remote|indirect|parsec|meta virtual).*")) continue;
                    out.add(new Gpu(name, vendor, (int) g.path("mb").asLong(0)));
                }
            }
        } catch (RuntimeException ignored) {
            // registry not readable
        }
        return out;
    }

    static String vendor(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.contains("nvidia") || n.contains("geforce") || n.contains("rtx") || n.contains("quadro")) return "nvidia";
        if (n.contains("amd") || n.contains("radeon")) return "amd";
        if (n.contains("intel") || n.contains("arc")) return "intel";
        return "other";
    }

    /** Returns the first hardware H.264 encoder that actually works on this PC, or "libx264". */
    static String hwEncoder(List<Gpu> gpus) {
        if (!Files.exists(Ffmpeg.ffmpeg())) return "libx264";
        List<String> candidates = new ArrayList<>();
        for (Gpu g : gpus) {
            switch (g.vendor()) {
                case "nvidia" -> candidates.add("h264_nvenc");
                case "amd" -> candidates.add("h264_amf");
                case "intel" -> candidates.add("h264_qsv");
                default -> { }
            }
        }
        for (String enc : candidates.stream().distinct().toList()) {
            Proc.Result r = Proc.run(List.of(Ffmpeg.ffmpeg().toString(), "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "color=c=black:s=640x360:d=0.5", "-c:v", enc, "-f", "null", "-"), null, Duration.ofSeconds(30));
            if (r.ok()) return enc;
        }
        return "libx264";
    }

    public static String tier(Specs s) {
        String forced = Config.get().str("HARDWARE_PROFILE", "auto").toLowerCase(Locale.ROOT);
        if (TIERS.contains(forced)) return forced;
        double vram = s.bestVramMb() / 1024.0, ram = s.ramMb() / 1024.0;
        if (vram >= 15.5) return "ultra";
        if (vram >= 7.5 || ram >= 31) return "high";
        if (vram >= 3.5 || ram >= 11.5) return "mid";
        return "low";
    }

    static String pickModel(String tier, List<String> installed) {
        List<String> prefs = MODEL_PREFS.get(tier);
        for (String want : prefs) {
            for (String have : installed) {
                if (have.equals(want) || have.equals(want + ":latest")) return have;
            }
        }
        // Something else is installed: use it rather than a model the user has not pulled.
        for (String have : installed) if (!have.contains("embed")) return have;
        return prefs.get(0);
    }

    /** Settings derived from the tier. Keys pinned in .env are left alone by apply(). */
    public static Map<String, String> profile(Specs s, String tier) {
        int t = TIERS.indexOf(tier);
        Map<String, String> p = new LinkedHashMap<>();
        p.put("OLLAMA_MODEL", pickModel(tier, s.ollamaModels()));
        p.put("OLLAMA_NUM_CTX", t >= 2 ? "32768" : t == 1 ? "16384" : "8192");
        p.put("SCRIPT_PASSES", t == 0 ? "2" : "3");
        p.put("VIDEO_ENCODER", s.hwEncoder());
        p.put("RENDER_PRESET", s.cores() >= 8 ? "medium" : "veryfast");
        int byRam = (int) Math.max(1, s.ramMb() / 1024 / 4);
        int byCpu = Math.max(1, s.cores() / 4);
        p.put("RENDER_JOBS", String.valueOf(Math.min(Math.min(byRam, byCpu) + (s.hwEncoder().equals("libx264") ? 0 : 1), 6)));
        p.put("TTS_THREADS", String.valueOf(Math.max(1, Math.min(s.cores(), 8))));
        boolean small = Files.exists(Config.get().path("WHISPER_SMALL_MODEL", "tools/whisper/ggml-small.en.bin"));
        p.put("WHISPER_MODEL", t >= 1 && small ? "tools/whisper/ggml-small.en.bin" : "tools/whisper/ggml-base.en.bin");
        boolean smallMulti = Files.exists(Config.get().path("WHISPER_SMALL_MULTI_MODEL", "tools/whisper/ggml-small.bin"));
        p.put("WHISPER_MULTI_MODEL", t >= 1 && smallMulti ? "tools/whisper/ggml-small.bin" : "tools/whisper/ggml-base.bin");
        // ACE-Step songs need an NVIDIA GPU with 4 GB+ VRAM (AMD/ROCm users can pin SONGS_ENABLED=true).
        boolean nvidia4 = s.gpus().stream().anyMatch(g -> g.vendor().equals("nvidia") && g.vramMb() >= 4000);
        p.put("SONGS_ENABLED", String.valueOf(nvidia4 && com.ytagent.media.SongGen.installed()));
        return p;
    }

    /** Detects hardware, applies the profile and logs a summary. Safe to call more than once. */
    public static synchronized Specs applyAtStartup() {
        Specs s = detect();
        String tier = tier(s);
        Map<String, String> profile = profile(s, tier);
        Config c = Config.get();
        Map<String, String> applied = new LinkedHashMap<>();
        profile.forEach((k, v) -> {
            c.setAuto(k, v);
            applied.put(k, c.isPinned(k) ? c.str(k, v) + " (pinned in .env)" : v);
        });
        current = s;
        currentTier = tier;
        currentProfile = applied;

        Log.info("hardware", summary());
        applied.forEach((k, v) -> Log.info("hardware", "  " + k + " = " + v));
        if (s.ollamaUp() && !s.ollamaModels().isEmpty() && !s.ollamaModels().contains(c.str("OLLAMA_MODEL", "")) && !c.isPinned("OLLAMA_MODEL")) {
            Log.warn("hardware", "Recommended model not installed. For best results run: ollama pull " + MODEL_PREFS.get(tier).get(0));
        } else if (!s.ollamaUp()) {
            Log.info("hardware", "Ollama not running; for this PC pull: " + MODEL_PREFS.get(tier).get(0));
        }
        save(s, tier, applied);
        return s;
    }

    public static String summary() {
        Specs s = current;
        if (s == null) return "hardware not detected yet";
        String gpu = s.gpus().isEmpty() ? "no GPU" : String.join(", ", s.gpus().stream()
                .map(g -> g.name() + (g.vramMb() > 0 ? " " + Math.round(g.vramMb() / 1024.0) + "GB" : "")).toList());
        return "%s: %d cores, %d GB RAM, %s, encoder %s -> tier %s".formatted(s.host(), s.cores(),
                Math.round(s.ramMb() / 1024.0), gpu, s.hwEncoder(), currentTier.toUpperCase(Locale.ROOT));
    }

    public static String tier() { return currentTier; }

    public static Specs specs() { return current; }

    private static void save(Specs s, String tier, Map<String, String> applied) {
        try {
            ObjectNode n = Json.object().put("detected_at", Instant.now().toString()).put("tier", tier);
            n.set("specs", Json.MAPPER.valueToTree(s));
            n.set("profile", Json.MAPPER.valueToTree(applied));
            Json.write(Config.get().dataDir().resolve("hardware.json"), n);
        } catch (RuntimeException ignored) {
            // informational only
        }
    }

    public static Map<String, String> profile() { return currentProfile; }
}
