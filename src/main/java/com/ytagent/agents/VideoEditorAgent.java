package com.ytagent.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.Config;
import com.ytagent.media.Captions;
import com.ytagent.media.Cast;
import com.ytagent.media.Ffmpeg;
import com.ytagent.media.Music;
import com.ytagent.media.Thumbnail;
import com.ytagent.media.WordTimer;
import com.ytagent.store.Store;
import com.ytagent.util.Log;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.stream.Stream;

/**
 * Agent 4: animates and assembles the video. Stills get Ken Burns zoom/pan, scenes are joined with
 * xfade transitions (plus a generated whoosh), captions pop in word by word, Shorts get a progress bar.
 */
public final class VideoEditorAgent {
    private static final String NAME = "editor";
    private static final String[][] GRADIENTS = {
            {"0x0f2027", "0x203a43", "0x2c5364"}, {"0x1a1a2e", "0x16213e", "0xe94560"},
            {"0x42275a", "0x734b6d", "0x1d2b64"}, {"0x134e5e", "0x71b280", "0x0b3d2e"},
            {"0x3a1c71", "0xd76d77", "0xffaf7b"}, {"0x000428", "0x004e92", "0x1cb5e0"}};
    private static final String[] TRANSITIONS = {"slideleft", "zoomin", "smoothup", "circleopen", "fade",
            "wipeleft", "slideup", "radial", "smoothleft", "dissolve"};
    private static final String[] AUTO_CAMERAS = {"push_in", "pan_right", "pull_out", "pan_up", "drift", "pan_left", "handheld"};

    record Clip(Path path, String type) {}

    private VideoEditorAgent() {}

    public static void run(Store.Video video) {
        Config c = Config.get();
        Config.Format f = c.format(video.format());
        JsonNode scenes = video.data().path("script").path("scenes");
        JsonNode assets = video.data().path("assets");
        Path dir = video.folder();
        int n = assets.size();
        boolean song = video.data().path("continuous_audio").asBoolean(false);
        if (n == 0) throw new IllegalStateException("No scene assets to edit");
        try {
            Files.createDirectories(dir.resolve("render"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        boolean story = f.isStory();
        // Dialogue dramas use quick hard cuts between lines (like the viral fruit Shorts).
        String transitionSetting = story ? c.str("STORY_TRANSITIONS", "none").toLowerCase(Locale.ROOT)
                : c.str("TRANSITIONS", "auto").toLowerCase(Locale.ROOT);
        double tr = transitionSetting.equals("none") || n < 2 ? 0
                : Math.max(0.2, Math.min(1.0, c.num("TRANSITION_SECONDS", 0.45)));

        double[] durs = new double[n];
        double[] starts = new double[n];
        double total = 0;
        for (int i = 0; i < n; i++) {
            double speech = assets.get(i).path("speech_seconds").asDouble();
            // Songs must play back without gaps, so scenes are exactly as long as their audio slice.
            durs[i] = song ? speech + (i == n - 1 ? 0.3 : 0)
                    : story ? speech + (i == n - 1 ? 1.2 : 0.18)
                    : Math.max(speech + (i == n - 1 ? 0.9 : 0.35), tr + 0.6);
            starts[i] = total;
            total += durs[i];
        }

        int jobs = (int) Math.max(1, c.num("RENDER_JOBS", 1));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(jobs);
        try {
            List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
            java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();
            for (int i = 0; i < n; i++) {
                final int idx = i;
                double vlen = durs[i] + (i < n - 1 ? tr : 0);
                String camera = scenes.path(i).path("camera").asText(i == 0 ? "crash_zoom" : "");
                futures.add(pool.submit(() -> {
                    renderScene(dir, f, assets.get(idx), vlen, sceneFile(idx), idx, camera);
                    Log.info(NAME, "  animated scene %d (%d/%d done, %s)".formatted(idx + 1, done.incrementAndGet(), n,
                            camera.isEmpty() ? "auto" : camera));
                }));
            }
            for (java.util.concurrent.Future<?> fu : futures) {
                try {
                    fu.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    throw e.getCause() instanceof RuntimeException re ? re : new IllegalStateException(e.getCause());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        buildVoice(dir, assets, durs);
        joinScenes(dir, f, durs, tr, transitionSetting);

        List<Captions.Scene> captionScenes = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            JsonNode s = scenes.path(i);
            captionScenes.add(new Captions.Scene(s.path("narration").asText(""), s.path("on_screen_text").asText(""),
                    starts[i], assets.get(i).path("speech_seconds").asDouble(), durs[i],
                    WordTimer.fromJson(assets.get(i).path("words"))));
        }
        boolean karaoke = !c.str("CAPTION_STYLE", "karaoke").equalsIgnoreCase("simple");
        String font = VideoGeneratorAgent.lang(video).captionFont();
        String ass;
        if (story || c.str("CAPTION_STYLE", "karaoke").equalsIgnoreCase("word")) {
            Cast cast = new Cast(video.data().path("script").path("characters"));
            List<String> colors = new ArrayList<>();
            for (int i = 0; i < n; i++) colors.add(cast.color(scenes.path(i).path("speaker").asText("")));
            ass = Captions.buildWords(captionScenes, colors, f, font);
        } else {
            ass = Captions.build(captionScenes, f, karaoke, font);
        }
        try {
            Files.writeString(dir.resolve("captions.ass"), ass);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        Log.info(NAME, "Final pass: look FX, captions, progress bar, music, sound effects");
        Music.Track music = finalPass(dir, f, starts, total, tr, video.data().path("script").path("music_mood").asText(""), song);

        Ffmpeg.run(dir, List.of("-ss", fmt(Math.min(total * 0.3, 20)), "-i", "render/body.mp4", "-frames:v", "1", "-q:v", "2", "render/frame.jpg"));
        String thumbText = video.data().path("script").path("thumbnail_text").asText("").strip();
        if (thumbText.isEmpty()) thumbText = video.data().path("script").path("title").asText("").replace("#Shorts", "").strip();
        Thumbnail.render(dir.resolve("render/frame.jpg"), thumbText, dir.resolve("thumbnail.jpg"), f.isShort());

        ObjectNode render = video.data().putObject("render");
        render.put("file", "final.mp4").put("thumbnail", "thumbnail.jpg")
                .put("duration_s", Math.round(Ffmpeg.duration(dir.resolve("final.mp4")) * 10) / 10.0)
                .put("width", f.width()).put("height", f.height())
                .put("music", music == null ? "" : music.file().getFileName().toString())
                .put("music_credit", music == null ? "" : music.credit())
                .put("transitions", tr > 0).put("caption_style", karaoke ? "karaoke" : "simple")
                .put("size_mb", Math.round(dir.resolve("final.mp4").toFile().length() / 1048576.0 * 10) / 10.0);
        video.save();
        cleanup(dir);
        Log.info(NAME, "Rendered final.mp4 (%.1fs)".formatted(render.path("duration_s").asDouble()));
    }

    private static String sceneFile(int i) { return String.format(Locale.ROOT, "render/scene_%03d.mp4", i); }

    static List<Clip> clips(JsonNode asset) {
        List<Clip> out = new ArrayList<>();
        for (JsonNode cl : asset.path("clips")) {
            String p = cl.isTextual() ? cl.asText() : cl.path("path").asText();
            String type = cl.isTextual() ? "video" : cl.path("type").asText("video");
            if (p.isEmpty()) continue;
            Path resolved = Config.get().resolve(p);
            if (Files.exists(resolved)) out.add(new Clip(resolved, type));
        }
        return out;
    }

    /** Renders one scene as video only (audio is assembled separately so transitions can overlap). */
    private static void renderScene(Path dir, Config.Format f, JsonNode asset, double dur, String out, int index, String camera) {
        int w = f.width(), h = f.height();
        int fps = (int) Config.get().num("VIDEO_FPS", 30);
        List<Clip> clips = clips(asset);
        List<String> args = new ArrayList<>();
        StringBuilder fc = new StringBuilder();

        if (clips.isEmpty()) {
            String[] g = GRADIENTS[index % GRADIENTS.length];
            args.addAll(List.of("-f", "lavfi", "-i", "gradients=s=%dx%d:r=%d:c0=%s:c1=%s:c2=%s:nb_colors=3:speed=0.015:seed=%d:d=%s"
                    .formatted(w, h, fps, g[0], g[1], g[2], index * 7 + 1, fmt(dur))));
            fc.append("[0:v]setsar=1,format=yuv420p[v]");
        } else {
            double seg = dur / clips.size();
            for (int k = 0; k < clips.size(); k++) {
                Clip cl = clips.get(k);
                String cam = k == 0 && !camera.isEmpty() ? camera : AUTO_CAMERAS[Math.floorMod(index + k, AUTO_CAMERAS.length)];
                if (cl.type().equals("video") || cl.type().equals("ai_video")) {
                    args.addAll(List.of("-stream_loop", "-1", "-i", cl.path().toString()));
                    // AI motion clips already move: only the punchy crash zoom is layered on top of them.
                    String cam2 = cl.type().equals("ai_video") && !cam.equals("crash_zoom") ? "none" : cam;
                    fc.append("[%d:v]scale=%d:%d:force_original_aspect_ratio=increase,crop=%d:%d,setsar=1,fps=%d,trim=duration=%s,setpts=PTS-STARTPTS%s[c%d];"
                            .formatted(k, w, h, w, h, fps, fmt(seg), videoCamera(cam2, w, h, fps), k));
                } else {
                    args.addAll(List.of("-i", cl.path().toString()));
                    int frames = (int) Math.ceil(seg * fps) + 1;
                    // Oversample the still so zoompan moves smoothly instead of jittering pixel by pixel.
                    int bw = even(w * 1.5), bh = even(h * 1.5);
                    String trimWatermark = cl.type().equals("ai_image") ? "crop=iw:ih*0.925:0:0," : "";
                    fc.append("[%d:v]%sscale=%d:%d:force_original_aspect_ratio=increase,crop=%d:%d,setsar=1,%s,trim=duration=%s,setpts=PTS-STARTPTS[c%d];"
                            .formatted(k, trimWatermark, bw, bh, bw, bh, kenBurns(cam, frames, w, h, fps), fmt(seg), k));
                }
            }
            for (int k = 0; k < clips.size(); k++) fc.append("[c").append(k).append(']');
            fc.append("concat=n=%d:v=1:a=0,format=yuv420p[v]".formatted(clips.size()));
        }
        args.addAll(List.of("-filter_complex", fc.toString(), "-map", "[v]", "-t", fmt(dur), "-r", String.valueOf(fps), "-an"));
        args.addAll(Ffmpeg.video(false));
        args.add(out);
        Ffmpeg.run(dir, args);
    }

    /**
     * Higgsfield-style camera moves on stills via zoompan (on = output frame, N = frames in the shot):
     * push_in, pull_out, pan_left/right/up, crash_zoom (fast punch then creep), handheld (organic shake), drift.
     */
    static String kenBurns(String camera, int frames, int w, int h, int fps) {
        int n = frames;
        String cx = "x='iw/2-(iw/zoom/2)'", cy = "y='ih/2-(ih/zoom/2)'";
        String move = switch (camera) {
            case "pull_out" -> "z='1.2-0.18*on/%d':%s:%s".formatted(n, cx, cy);
            case "pan_left" -> "z='1.15':x='(iw-iw/zoom)*(1-on/%d)':%s".formatted(n, cy);
            case "pan_right" -> "z='1.15':x='(iw-iw/zoom)*on/%d':%s".formatted(n, cy);
            case "pan_up" -> "z='1.15':%s:y='(ih-ih/zoom)*(1-on/%d)'".formatted(cx, n);
            case "crash_zoom" -> "z='if(lt(on,6),1+0.3*on/6,1.3+0.08*(on-6)/%d)':%s:%s".formatted(n, cx, cy);
            case "handheld" -> ("z='1.12+0.01*sin(on/9)':x='iw/2-(iw/zoom/2)+iw*(0.006*sin(on/5)+0.002*sin(on/2.3))'"
                    + ":y='ih/2-(ih/zoom/2)+ih*0.005*cos(on/6)'");
            case "drift" -> "z='1.08+0.06*on/%d':x='iw/2-(iw/zoom/2)+iw*0.03*on/%d':%s".formatted(n, n, cy);
            default -> "z='1+0.18*on/%d':%s:%s".formatted(n, cx, cy);
        };
        return "zoompan=%s:d=%d:s=%dx%d:fps=%d".formatted(move, n, w, h, fps);
    }

    /** Camera moves for stock video (in = input frame index). */
    static String videoCamera(String camera, int w, int h, int fps) {
        String center = "x='iw/2-(iw/zoom/2)':y='ih/2-(ih/zoom/2)'";
        return switch (camera) {
            case "handheld" -> ",scale=%d:%d,crop=%d:%d:x='(iw-ow)/2+iw*0.008*sin(t*2.7)':y='(ih-oh)/2+ih*0.006*cos(t*2.1)'"
                    .formatted(even(w * 1.06), even(h * 1.06), w, h);
            case "crash_zoom" -> ",zoompan=z='if(lt(in,6),1+0.05*in,min(1.3+0.002*(in-6),1.45))':%s:d=1:s=%dx%d:fps=%d"
                    .formatted(center, w, h, fps);
            case "push_in", "drift" -> ",zoompan=z='min(1+0.0025*in,1.2)':%s:d=1:s=%dx%d:fps=%d".formatted(center, w, h, fps);
            default -> "";
        };
    }

    /** Concatenates scene voiceovers, each padded to its scene length, into one narration track. */
    private static void buildVoice(Path dir, JsonNode assets, double[] durs) {
        List<String> args = new ArrayList<>();
        StringBuilder fc = new StringBuilder();
        for (int i = 0; i < durs.length; i++) {
            args.addAll(List.of("-i", dir.resolve(assets.get(i).path("audio").asText()).toString()));
            fc.append("[%d:a]aresample=48000,aformat=sample_fmts=fltp:channel_layouts=stereo,apad=whole_dur=%s,atrim=end=%s,asetpts=PTS-STARTPTS[a%d];"
                    .formatted(i, fmt(durs[i]), fmt(durs[i]), i));
        }
        for (int i = 0; i < durs.length; i++) fc.append("[a").append(i).append(']');
        fc.append("concat=n=%d:v=0:a=1[a]".formatted(durs.length));
        args.addAll(List.of("-filter_complex", fc.toString(), "-map", "[a]", "-c:a", "pcm_s16le", "render/voice.wav"));
        Ffmpeg.run(dir, args);
    }

    /** Joins scenes with xfade. Each scene (except the last) is rendered tr seconds longer to cover the overlap. */
    private static void joinScenes(Path dir, Config.Format f, double[] durs, double tr, String setting) {
        int n = durs.length;
        if (tr <= 0) {
            StringBuilder list = new StringBuilder();
            for (int i = 0; i < n; i++) list.append("file '").append(sceneFile(i).substring("render/".length())).append("'\n");
            try {
                Files.writeString(dir.resolve("render/concat.txt"), list.toString());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            Ffmpeg.run(dir, List.of("-f", "concat", "-safe", "0", "-i", "render/concat.txt", "-c", "copy", "render/body.mp4"));
            return;
        }
        int fps = (int) Config.get().num("VIDEO_FPS", 30);
        List<String> args = new ArrayList<>();
        StringBuilder fc = new StringBuilder();
        for (int i = 0; i < n; i++) {
            args.addAll(List.of("-i", sceneFile(i)));
            fc.append("[%d:v]fps=%d,format=yuv420p,setsar=1,settb=AVTB[s%d];".formatted(i, fps, i));
        }
        int seed = new Random().nextInt(TRANSITIONS.length);
        String prev = "s0";
        double offset = 0;
        for (int k = 1; k < n; k++) {
            offset += durs[k - 1];
            String type = setting.equals("auto") ? TRANSITIONS[(seed + k) % TRANSITIONS.length] : setting;
            String out = k == n - 1 ? "v" : "x" + k;
            fc.append("[%s][s%d]xfade=transition=%s:duration=%s:offset=%s[%s]".formatted(prev, k, type, fmt(tr), fmt(offset), out));
            if (k < n - 1) fc.append(';');
            prev = out;
        }
        args.addAll(List.of("-filter_complex", fc.toString(), "-map", "[v]", "-an"));
        args.addAll(Ffmpeg.video(false));
        args.add("render/body.mp4");
        Ffmpeg.run(dir, args);
    }

    private static Music.Track finalPass(Path dir, Config.Format f, double[] starts, double total, double tr, String mood,
                                         boolean song) {
        Config c = Config.get();
        int fps = (int) c.num("VIDEO_FPS", 30);
        List<String> args = new ArrayList<>(List.of("-i", "render/body.mp4", "-i", "render/voice.wav"));
        int nextInput = 2;
        StringBuilder fc = new StringBuilder("[0:v]").append(lookFx(starts, tr)).append("subtitles=captions.ass");

        String bar = c.str("PROGRESS_BAR", "short").toLowerCase(Locale.ROOT);
        if (bar.equals("all") || (bar.equals("short") && f.isShort())) {
            int bh = f.isShort() ? 12 : 8;
            fc.append("[vs];color=c=0xFF3D57:s=%dx%d:r=%d[bar];[vs][bar]overlay=x='-w+w*t/%s':y=H-h:shortest=1[v];"
                    .formatted(f.width(), bh, fps, fmt(total)));
        } else {
            fc.append("[v];");
        }

        Music.Track music = song ? null : Music.pick(mood, total);
        fc.append("[1:a]aformat=sample_rates=48000:channel_layouts=stereo");
        fc.append(music != null ? ",asplit=2[voice][vkey];" : "[voice];");
        List<String> mix = new ArrayList<>(List.of("[voice]"));
        if (music != null) {
            args.addAll(List.of("-stream_loop", "-1", "-i", music.file().toString()));
            // Sidechain ducking: music dips automatically whenever the narrator speaks.
            fc.append("[%d:a]aresample=48000,aformat=sample_fmts=fltp:channel_layouts=stereo,volume=%s[m0];"
                    .formatted(nextInput++, fmt(c.num("MUSIC_VOLUME", 0.12))));
            fc.append("[m0][vkey]sidechaincompress=threshold=0.03:ratio=6:attack=20:release=400[music];");
            mix.add("[music]");
        }
        int cuts = starts.length - 1;
        if (tr > 0 && cuts > 0 && c.bool("SFX", true) && !song) {
            makeWhoosh(dir, c.num("SFX_VOLUME", 0.25));
            args.addAll(List.of("-i", "render/whoosh.wav"));
            fc.append("[%d:a]aformat=sample_rates=48000:channel_layouts=stereo,asplit=%d".formatted(nextInput++, cuts));
            for (int k = 1; k <= cuts; k++) fc.append("[w").append(k).append(']');
            fc.append(';');
            for (int k = 1; k <= cuts; k++) {
                long delayMs = Math.max(0, Math.round((starts[k] - 0.25) * 1000));
                fc.append("[w%d]adelay=delays=%d:all=1[d%d];".formatted(k, delayMs, k));
                mix.add("[d" + k + "]");
            }
        }
        String fadeOut = "afade=t=out:st=%s:d=1.5".formatted(fmt(Math.max(0, total - 1.5)));
        if (mix.size() == 1) {
            fc.append("[voice]").append(fadeOut).append("[a]");
        } else {
            fc.append(String.join("", mix)).append("amix=inputs=%d:duration=first:dropout_transition=0:normalize=0,alimiter=limit=0.95,%s[a]"
                    .formatted(mix.size(), fadeOut));
        }

        args.addAll(List.of("-filter_complex", fc.toString(), "-map", "[v]", "-map", "[a]", "-t", fmt(total)));
        args.addAll(Ffmpeg.video(true));
        args.addAll(Ffmpeg.audio());
        args.addAll(List.of("-movflags", "+faststart", "final.mp4"));
        Ffmpeg.run(dir, args);
        return music;
    }

    /**
     * Cinematic look: warm exposure flash at every cut (light-leak feel), film grain and vignette.
     * The flash uses per-frame eq expressions, which are cheap compared with per-pixel blending.
     */
    static String lookFx(double[] starts, double tr) {
        Config c = Config.get();
        StringBuilder fx = new StringBuilder();
        if (c.bool("LIGHT_LEAKS", true) && tr > 0 && starts.length > 1) {
            StringBuilder k = new StringBuilder();
            for (int i = 1; i < starts.length; i++) {
                if (k.length() > 0) k.append('+');
                k.append("max(0,1-abs(t-%s)/0.35)".formatted(fmt(starts[i])));
            }
            fx.append("eq=eval=frame:brightness='0.09*(%s)':gamma_r='1+0.22*(%s)':gamma_b='1-0.12*(%s)',"
                    .formatted(k, k, k));
        }
        int grain = (int) c.num("FILM_GRAIN", 5);
        if (grain > 0) fx.append("noise=alls=").append(grain).append(":allf=t,");
        if (c.bool("VIGNETTE", true)) fx.append("vignette=angle=PI/5,");
        return fx.toString();
    }

    /** Synthesizes a short "whoosh" from filtered pink noise, so no sound-effect download is needed. */
    private static void makeWhoosh(Path dir, double volume) {
        Ffmpeg.run(dir, List.of("-f", "lavfi", "-i", "anoisesrc=color=pink:duration=0.6:amplitude=0.8:sample_rate=48000",
                "-af", "highpass=f=350,lowpass=f=5000,afade=t=in:st=0:d=0.3:curve=exp,afade=t=out:st=0.3:d=0.3:curve=exp,volume=" + fmt(volume),
                "-ac", "2", "render/whoosh.wav"));
    }

    private static void cleanup(Path dir) {
        try (Stream<Path> s = Files.list(dir.resolve("render"))) {
            s.filter(p -> !p.getFileName().toString().equals("frame.jpg")).forEach(p -> p.toFile().delete());
        } catch (IOException ignored) {
            // intermediate files are only a disk-space concern
        }
    }

    private static int even(double v) { return (int) Math.round(v / 2) * 2; }

    static String fmt(double v) { return String.format(Locale.ROOT, "%.3f", v); }
}
