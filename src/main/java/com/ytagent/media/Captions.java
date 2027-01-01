package com.ytagent.media;

import com.ytagent.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Builds an .ass subtitle file (burned in by ffmpeg/libass).
 * Karaoke style: short caption chunks pop in and the spoken word is highlighted in yellow.
 */
public final class Captions {
    public record Scene(String narration, String onScreenText, double start, double speechSeconds, double totalSeconds,
                        List<WordTimer.Word> words) {
        public Scene(String narration, String onScreenText, double start, double speechSeconds, double totalSeconds) {
            this(narration, onScreenText, start, speechSeconds, totalSeconds, null);
        }
    }

    public record Chunk(String text, double start, double end) {}

    private static final String HIGHLIGHT = "{\\c&H0000E5FF&}";
    private static final String NORMAL = "{\\c&H00FFFFFF&}";
    private static final String POP = "{\\fad(60,0)\\fscx75\\fscy75\\t(0,110,\\fscx100\\fscy100)}";
    private static final String TITLE_POP = "{\\fad(150,150)\\fscx60\\fscy60\\t(0,200,\\fscx110\\fscy110)\\t(200,320,\\fscx100\\fscy100)}";

    private Captions() {}

    /** Splits narration into short chunks timed proportionally to their length. */
    public static List<Chunk> chunks(String narration, double start, double seconds, int wordsPerChunk) {
        String[] words = narration.strip().split("\\s+");
        List<String> groups = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int n = 0;
        for (String w : words) {
            if (w.isEmpty()) continue;
            if (cur.length() > 0) cur.append(' ');
            cur.append(w);
            n++;
            boolean sentenceEnd = w.matches(".*[.!?;:,]$");
            if (n >= wordsPerChunk || (sentenceEnd && n >= Math.max(2, wordsPerChunk / 2))) {
                groups.add(cur.toString());
                cur.setLength(0);
                n = 0;
            }
        }
        if (cur.length() > 0) groups.add(cur.toString());
        return split(groups, start, seconds);
    }

    private static List<Chunk> split(List<String> parts, double start, double seconds) {
        double totalWeight = parts.stream().mapToDouble(g -> g.length() + 3).sum();
        List<Chunk> out = new ArrayList<>();
        double t = start;
        for (String g : parts) {
            double d = seconds * (g.length() + 3) / totalWeight;
            out.add(new Chunk(g, t, t + d));
            t += d;
        }
        return out;
    }

    public static String build(List<Scene> scenes, Config.Format f, boolean karaoke) {
        return build(scenes, f, karaoke, Config.get().str("CAPTION_FONT", "Arial"));
    }

    public static String build(List<Scene> scenes, Config.Format f, boolean karaoke, String font) {
        boolean vertical = f.isShort();
        int w = f.width(), h = f.height();
        int captionSize = vertical ? 92 : Math.round(h * 0.055f);
        int titleSize = vertical ? 78 : Math.round(h * 0.06f);
        int marginV = vertical ? Math.round(h * 0.28f) : Math.round(h * 0.07f);

        StringBuilder sb = new StringBuilder();
        sb.append("[Script Info]\nScriptType: v4.00+\nWrapStyle: 0\nScaledBorderAndShadow: yes\n")
                .append("PlayResX: ").append(w).append("\nPlayResY: ").append(h).append("\n\n");
        sb.append("[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, "
                + "BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, "
                + "Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n");
        sb.append(String.format(Locale.ROOT,
                "Style: Caption,%s,%d,&H00FFFFFF,&H0000FFFF,&H00000000,&H96000000,-1,0,0,0,100,100,0,0,1,%d,2,2,%d,%d,%d,1%n",
                font, captionSize, vertical ? 7 : 4, w / 12, w / 12, marginV));
        sb.append(String.format(Locale.ROOT,
                "Style: Title,%s,%d,&H0000E5FF,&H00FFFFFF,&H00000000,&HA0000000,-1,0,0,0,100,100,0,0,3,%d,0,8,%d,%d,%d,1%n%n",
                font, titleSize, vertical ? 18 : 12, w / 14, w / 14, vertical ? Math.round(h * 0.12f) : Math.round(h * 0.06f)));
        sb.append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n");

        int wordsPerChunk = vertical ? 3 : 7;
        for (Scene s : scenes) {
            if (s.onScreenText() != null && !s.onScreenText().isBlank()) {
                sb.append(event("Title", s.start(), s.start() + s.totalSeconds(), TITLE_POP + escape(s.onScreenText())));
            }
            if (s.words() != null && !s.words().isEmpty()) {
                timedEvents(sb, s, wordsPerChunk, vertical, karaoke);
                continue;
            }
            for (Chunk c : chunks(s.narration(), s.start(), s.speechSeconds(), wordsPerChunk)) {
                String text = vertical ? c.text().toUpperCase(Locale.ROOT) : c.text();
                if (!karaoke) {
                    sb.append(event("Caption", c.start(), c.end(), escape(text)));
                    continue;
                }
                String[] words = text.split(" ");
                List<Chunk> timing = split(List.of(words), c.start(), c.end() - c.start());
                for (int k = 0; k < words.length; k++) {
                    StringBuilder line = new StringBuilder(k == 0 ? POP : "");
                    for (int j = 0; j < words.length; j++) {
                        if (j > 0) line.append(' ');
                        line.append(j == k ? HIGHLIGHT + escape(words[j]) + NORMAL : escape(words[j]));
                    }
                    sb.append(event("Caption", timing.get(k).start(), timing.get(k).end(), line.toString()));
                }
            }
        }
        return sb.toString();
    }

    /** Captions driven by real word timings (from whisper): each chunk lasts until the next one starts. */
    private static void timedEvents(StringBuilder sb, Scene s, int wordsPerChunk, boolean vertical, boolean karaoke) {
        List<List<WordTimer.Word>> groups = new ArrayList<>();
        List<WordTimer.Word> cur = new ArrayList<>();
        for (WordTimer.Word w : s.words()) {
            cur.add(w);
            boolean sentenceEnd = w.text().matches(".*[.!?;:,]$");
            if (cur.size() >= wordsPerChunk || (sentenceEnd && cur.size() >= Math.max(2, wordsPerChunk / 2))) {
                groups.add(cur);
                cur = new ArrayList<>();
            }
        }
        if (!cur.isEmpty()) groups.add(cur);
        // Avoid a lone sentence-final word ("BIG.") flashing up as its own caption.
        for (int g = groups.size() - 1; g > 0; g--) {
            if (groups.get(g).size() == 1 && groups.get(g - 1).size() <= wordsPerChunk) {
                groups.get(g - 1).addAll(groups.remove(g));
            }
        }
        double sceneEnd = s.start() + s.totalSeconds();
        for (int g = 0; g < groups.size(); g++) {
            List<WordTimer.Word> ws = groups.get(g);
            double chunkEnd = g + 1 < groups.size()
                    ? s.start() + groups.get(g + 1).get(0).start()
                    : Math.min(sceneEnd, s.start() + ws.get(ws.size() - 1).end() + 0.25);
            String[] texts = ws.stream().map(w -> vertical ? w.text().toUpperCase(Locale.ROOT) : w.text()).toArray(String[]::new);
            if (!karaoke) {
                sb.append(event("Caption", s.start() + ws.get(0).start(), chunkEnd, escape(String.join(" ", texts))));
                continue;
            }
            for (int k = 0; k < ws.size(); k++) {
                double start = s.start() + (k == 0 ? ws.get(0).start() : ws.get(k).start());
                double end = k + 1 < ws.size() ? s.start() + ws.get(k + 1).start() : chunkEnd;
                if (end <= start) continue;
                StringBuilder line = new StringBuilder(k == 0 ? POP : "");
                for (int j = 0; j < texts.length; j++) {
                    if (j > 0) line.append(' ');
                    line.append(j == k ? HIGHLIGHT + escape(texts[j]) + NORMAL : escape(texts[j]));
                }
                sb.append(event("Caption", start, end, line.toString()));
            }
        }
    }

    /**
     * Story style (like viral "AI fruit" Shorts): one big word at a time in the middle of the screen,
     * popping in; each speaker's words get their own color.
     */
    public static String buildWords(List<Scene> scenes, List<String> speakerColors, Config.Format f, String font) {
        int w = f.width(), h = f.height();
        int size = f.isShort() ? 118 : Math.round(h * 0.08f);
        StringBuilder sb = new StringBuilder();
        sb.append("[Script Info]\nScriptType: v4.00+\nWrapStyle: 0\nScaledBorderAndShadow: yes\n")
                .append("PlayResX: ").append(w).append("\nPlayResY: ").append(h).append("\n\n");
        sb.append("[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, "
                + "BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, "
                + "Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n");
        sb.append(String.format(Locale.ROOT,
                "Style: Word,%s,%d,&H00FFFFFF,&H00FFFFFF,&H00000000,&H80000000,-1,0,0,0,100,100,1,0,1,%d,4,5,%d,%d,%d,1%n%n",
                font, size, f.isShort() ? 9 : 6, w / 12, w / 12, Math.round(h * 0.06f)));
        sb.append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n");
        String pop = "{\\fad(40,0)\\fscx70\\fscy70\\t(0,90,\\fscx108\\fscy108)\\t(90,160,\\fscx100\\fscy100)}";
        for (int i = 0; i < scenes.size(); i++) {
            Scene s = scenes.get(i);
            String color = speakerColors == null || i >= speakerColors.size() || speakerColors.get(i) == null
                    ? "" : "{\\c" + speakerColors.get(i) + "}";
            List<WordTimer.Word> words = s.words();
            if (words == null || words.isEmpty()) {
                words = new ArrayList<>();
                for (Chunk c : chunks(s.narration(), 0, s.speechSeconds(), 1)) words.add(new WordTimer.Word(c.text(), c.start(), c.end()));
            }
            for (int k = 0; k < words.size(); k++) {
                double start = s.start() + words.get(k).start();
                // each word stays until the next one starts (no flicker); the last one holds briefly
                double end = k + 1 < words.size() ? s.start() + words.get(k + 1).start()
                        : Math.min(s.start() + s.totalSeconds(), s.start() + words.get(k).end() + 0.35);
                if (end - start < 0.04) continue;
                String text = words.get(k).text().toUpperCase(Locale.ROOT);
                sb.append(event("Word", start, end, pop + color + escape(text)));
            }
        }
        return sb.toString();
    }

    private static String event(String style, double start, double end, String text) {
        return "Dialogue: 0," + ts(start) + "," + ts(end) + "," + style + ",,0,0,0,," + text + "\n";
    }

    static String ts(double seconds) {
        long cs = Math.round(seconds * 100);
        return String.format(Locale.ROOT, "%d:%02d:%02d.%02d", cs / 360000, (cs / 6000) % 60, (cs / 100) % 60, cs % 100);
    }

    static String escape(String s) {
        return s.replace("\\", "\\\\").replace("{", "(").replace("}", ")").replaceAll("\\R", "\\\\N");
    }
}
