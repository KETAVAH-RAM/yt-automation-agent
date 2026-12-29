package com.ytagent.media;

import com.ytagent.Config;
import com.ytagent.util.Log;
import com.ytagent.util.Proc;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class Ffmpeg {
    private static final Set<String> HW_ENCODERS = Set.of("h264_nvenc", "h264_qsv", "h264_amf");
    private static volatile boolean hwBroken;

    private Ffmpeg() {}

    public static Path ffmpeg() { return Config.get().path("FFMPEG_PATH", "tools/ffmpeg/bin/ffmpeg.exe"); }

    public static Path ffprobe() { return ffmpeg().resolveSibling(ffmpeg().getFileName().toString().replace("ffmpeg", "ffprobe")); }

    public static double duration(Path media) {
        Proc.Result r = Proc.check(List.of(ffprobe().toString(), "-v", "error", "-show_entries", "format=duration",
                "-of", "default=noprint_wrappers=1:nokey=1", media.toString()), null, Duration.ofMinutes(1));
        return Double.parseDouble(r.stdout().strip());
    }

    public static boolean hasAudio(Path media) {
        Proc.Result r = Proc.run(List.of(ffprobe().toString(), "-v", "error", "-select_streams", "a",
                "-show_entries", "stream=index", "-of", "csv=p=0", media.toString()), null, Duration.ofMinutes(1));
        return r.ok() && !r.stdout().isBlank();
    }

    /**
     * Runs ffmpeg with -y -hide_banner prepended. If a GPU encoder fails (driver/session limits),
     * the command is retried once with libx264 and the rest of the run stays on libx264.
     */
    public static void run(Path cwd, List<String> args) {
        Duration timeout = Duration.ofMinutes((long) Config.get().num("RENDER_TIMEOUT_MINUTES", 60));
        try {
            Proc.check(command(args), cwd, timeout);
        } catch (IllegalStateException e) {
            int i = args.indexOf("-c:v");
            if (i < 0 || i + 1 >= args.size() || !HW_ENCODERS.contains(args.get(i + 1))) throw e;
            Log.warn("ffmpeg", args.get(i + 1) + " failed, switching to CPU encoder libx264");
            hwBroken = true;
            int end = args.indexOf("-pix_fmt") + 2;
            List<String> retry = new ArrayList<>(args.subList(0, i));
            retry.addAll(x264("20"));
            retry.addAll(args.subList(end, args.size()));
            Proc.check(command(retry), cwd, timeout);
        }
    }

    private static List<String> command(List<String> args) {
        List<String> cmd = new ArrayList<>(List.of(ffmpeg().toString(), "-y", "-hide_banner", "-loglevel", "error"));
        cmd.addAll(args);
        return cmd;
    }

    /** Video encoder args; always ends with "-pix_fmt X" (run() relies on that for its CPU fallback). */
    public static List<String> video(boolean finalPass) {
        String q = finalPass ? "20" : "18";
        if (hwBroken) return x264(q);
        return switch (Config.get().str("VIDEO_ENCODER", "libx264")) {
            case "h264_nvenc" -> List.of("-c:v", "h264_nvenc", "-preset", "p5", "-tune", "hq", "-rc", "vbr",
                    "-cq", finalPass ? "21" : "19", "-b:v", "0", "-pix_fmt", "yuv420p");
            case "h264_qsv" -> List.of("-c:v", "h264_qsv", "-preset", "medium", "-global_quality", finalPass ? "22" : "20",
                    "-pix_fmt", "nv12");
            case "h264_amf" -> List.of("-c:v", "h264_amf", "-quality", "quality", "-rc", "cqp",
                    "-qp_i", q, "-qp_p", q, "-pix_fmt", "yuv420p");
            default -> x264(q);
        };
    }

    private static List<String> x264(String crf) {
        return List.of("-c:v", "libx264", "-preset", Config.get().str("RENDER_PRESET", "veryfast"),
                "-crf", crf, "-pix_fmt", "yuv420p");
    }

    public static List<String> audio() {
        return List.of("-c:a", "aac", "-b:a", "192k", "-ar", "48000", "-ac", "2");
    }
}
