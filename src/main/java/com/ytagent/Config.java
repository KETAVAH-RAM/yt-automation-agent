package com.ytagent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** Settings from .env (project root) overridden by real environment variables. */
public final class Config {
    public record Format(String name, int width, int height, int minSeconds, int maxSeconds,
                         String sceneCount, String orientation) {
        public boolean isShort() { return name.equals("short") || name.equals("song") || name.equals("story"); }

        public boolean isSong() { return name.equals("song"); }

        public boolean isStory() { return name.equals("story"); }
    }

    private static Config instance;
    private final Map<String, String> values = new HashMap<>();
    // Values chosen by the hardware profile; used only when .env leaves a key blank or set to "auto".
    private final Map<String, String> autoValues = new java.util.concurrent.ConcurrentHashMap<>();
    public final Path root;

    private Config(Path root) {
        this.root = root;
        Path env = root.resolve(".env");
        if (Files.exists(env)) {
            try {
                values.putAll(parseEnv(Files.readString(env)));
            } catch (IOException e) {
                throw new IllegalStateException("Cannot read .env", e);
            }
        }
        System.getenv().forEach((k, v) -> { if (!v.isBlank()) values.put(k, v); });
    }

    public static synchronized Config get() {
        if (instance == null) {
            instance = new Config(Path.of(System.getProperty("ytagent.home", ".")).toAbsolutePath().normalize());
        }
        return instance;
    }

    static Map<String, String> parseEnv(String text) {
        Map<String, String> out = new HashMap<>();
        for (String raw : text.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#") || !line.contains("=")) continue;
            int eq = line.indexOf('=');
            String key = line.substring(0, eq).strip();
            String value = line.substring(eq + 1).strip();
            if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                    || value.startsWith("'") && value.endsWith("'"))) {
                value = value.substring(1, value.length() - 1);
            } else {
                int hash = value.indexOf(" #");
                if (hash >= 0) value = value.substring(0, hash).strip();
            }
            out.put(key, value);
        }
        return out;
    }

    public String str(String key, String def) {
        String v = values.get(key);
        if (v == null || v.isBlank() || v.strip().equalsIgnoreCase("auto")) {
            String auto = autoValues.get(key);
            return auto != null ? auto : def;
        }
        return v.strip();
    }

    /** True when the user pinned this key in .env/environment (not blank and not "auto"). */
    public boolean isPinned(String key) {
        String v = values.get(key);
        return v != null && !v.isBlank() && !v.strip().equalsIgnoreCase("auto");
    }

    public void setAuto(String key, String value) {
        if (value == null) autoValues.remove(key);
        else autoValues.put(key, value);
    }

    /** Stores paths under the project root as relative so the folder can be moved to another PC/drive. */
    public String portable(Path p) {
        Path abs = p.toAbsolutePath().normalize();
        return (abs.startsWith(root) ? root.relativize(abs) : abs).toString().replace('\\', '/');
    }

    public Path resolve(String stored) {
        Path p = Path.of(stored);
        return p.isAbsolute() ? p : root.resolve(p).normalize();
    }

    public boolean bool(String key, boolean def) { return Boolean.parseBoolean(str(key, String.valueOf(def))); }

    public double num(String key, double def) { return Double.parseDouble(str(key, String.valueOf(def))); }

    public Path path(String key, String def) { return root.resolve(str(key, def)).normalize(); }

    public Path dataDir() { return path("DATA_DIR", "data"); }

    public Path tmpDir() {
        Path dir = path("TMP_DIR", ".tmp");
        try { java.nio.file.Files.createDirectories(dir); } catch (java.io.IOException ignored) { }
        return dir;
    }

    public Format format(String name) {
        return switch (name) {
            case "short" -> new Format("short", 1080, 1920, 30, 58, "5-8", "portrait");
            case "song" -> new Format("song", 1080, 1920, 30, 59, "4-6", "portrait");
            case "story" -> new Format("story", 1080, 1920, 40, 60, "14-24", "portrait");
            case "long" -> {
                String[] wh = str("LONG_RESOLUTION", "1920x1080").toLowerCase().split("x");
                yield new Format("long", Integer.parseInt(wh[0]), Integer.parseInt(wh[1]), 300, 600, "18-30", "landscape");
            }
            default -> throw new IllegalArgumentException("Unknown format: " + name + " (use short|long|song|story)");
        };
    }
}
