package com.ytagent.media;

import com.ytagent.Config;
import com.ytagent.util.Proc;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits one long narration recording into per-scene clips. Boundaries are first estimated from each
 * scene's share of the text, then snapped to the nearest real pause (ffmpeg silencedetect).
 */
public final class AudioSplit {
    private static final Pattern START = Pattern.compile("silence_start: ([\\d.]+)");
    private static final Pattern END = Pattern.compile("silence_end: ([\\d.]+)");

    private AudioSplit() {}

    public static void split(Path full, List<String> texts, List<Path> outs) {
        double total = Ffmpeg.duration(full);
        double[] weights = texts.stream().mapToDouble(t -> t.strip().length() + 6).toArray();
        double[] cuts = snap(expected(weights, total), silences(full), total);
        for (int i = 0; i < outs.size(); i++) {
            double from = i == 0 ? 0 : cuts[i - 1];
            double to = i == outs.size() - 1 ? total : cuts[i];
            Ffmpeg.run(full.getParent(), List.of("-i", full.toString(), "-ss", fmt(from), "-to", fmt(to),
                    "-c:a", "pcm_s16le", outs.get(i).toString()));
        }
    }

    /** Expected boundary times (n-1 of them) from text-length proportions. */
    public static double[] expected(double[] weights, double total) {
        double sum = 0;
        for (double w : weights) sum += w;
        double[] out = new double[weights.length - 1];
        double acc = 0;
        for (int i = 0; i < out.length; i++) {
            acc += weights[i];
            out[i] = total * acc / sum;
        }
        return out;
    }

    /** Silence midpoints in seconds. */
    static List<Double> silences(Path wav) {
        Proc.Result r = Proc.run(List.of(Ffmpeg.ffmpeg().toString(), "-hide_banner", "-i", wav.toString(),
                "-af", "silencedetect=noise=-35dB:d=0.18", "-f", "null", "-"), null, Duration.ofMinutes(2));
        List<Double> out = new ArrayList<>();
        Matcher s = START.matcher(r.stderr()), e = END.matcher(r.stderr());
        while (s.find() && e.find()) out.add((Double.parseDouble(s.group(1)) + Double.parseDouble(e.group(1))) / 2);
        return out;
    }

    /** Moves each expected cut to the closest unused pause within a window; keeps cuts increasing. */
    public static double[] snap(double[] expected, List<Double> pauses, double total) {
        double[] out = new double[expected.length];
        double avg = total / (expected.length + 1);
        double window = Math.max(1.2, avg * 0.35);
        double prev = 0;
        int from = 0;
        for (int i = 0; i < expected.length; i++) {
            double best = expected[i], bestDist = window;
            for (int k = from; k < pauses.size(); k++) {
                double p = pauses.get(k);
                if (p <= prev + 0.4) continue;
                double d = Math.abs(p - expected[i]);
                if (d < bestDist) { bestDist = d; best = p; from = k + 1; }
            }
            best = Math.max(best, prev + 0.4);
            best = Math.min(best, total - 0.4 * (expected.length - i));
            out[i] = best;
            prev = best;
        }
        return out;
    }

    private static String fmt(double v) { return String.format(Locale.ROOT, "%.3f", v); }
}
