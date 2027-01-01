package com.ytagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ytagent.agents.VideoEditorAgent;
import com.ytagent.agents.VideoGeneratorAgent;
import com.ytagent.ai.Ai;
import com.ytagent.media.AiImages;
import com.ytagent.media.Ffmpeg;
import com.ytagent.media.Lang;
import com.ytagent.media.SongGen;
import com.ytagent.media.StockFootage;
import com.ytagent.media.Tts;
import com.ytagent.media.WordTimer;
import com.ytagent.store.Store;
import com.ytagent.util.Json;
import com.ytagent.web.Dashboard;
import com.ytagent.youtube.YouTubeData;
import com.ytagent.youtube.YouTubeUploader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class App {
    private static final String USAGE = """
            YouTube content automation agent (free AI: Ollama / Gemini / Groq / OpenRouter, or Claude)

            Usage: yt.cmd <command> [options]

              serve [--port 8787]                       Approval dashboard (recommended)
              run [--niche "..."] [--format short|long|both|song|story] [--ideas 1] [--languages en,hi,te,pa]
                                                        Niche -> competitors -> generate -> edit -> review
                                                        (first language = original, others = adapted versions)
              list                                      Show all videos and their status
              approve <videoId> [--privacy private|unlisted|public]
              reject <videoId> [--reason "..."]
              revise <videoId> --feedback "..."         Rewrite + re-render with your notes
              upload <videoId> [--privacy ...]          Retry an upload of an approved video
              auth                                      One-time YouTube OAuth login for uploads
              check                                     Verify tools, keys and AI providers
              hardware                                  Show detected CPU/RAM/GPU and the chosen quality tier
              selftest [--language en|hi|te] [--format story]
                                                        Render a sample Short / AI fruit story (no LLM needed)
            """;

    private App() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || args[0].equals("help") || args[0].equals("--help")) {
            System.out.println(USAGE);
            return;
        }
        Map<String, String> opts = options(args);
        String cmd = args[0];
        if (List.of("serve", "run", "revise", "selftest", "check", "hardware").contains(cmd)) {
            // Detect GPU/RAM before any agent runs so the best settings for this PC are used.
            Hardware.applyAtStartup();
        }
        switch (cmd) {
            case "hardware" -> System.out.println("\n" + Hardware.summary());
            case "serve" -> {
                new Dashboard().start(Integer.parseInt(opts.getOrDefault("port", "8787")));
                Thread.currentThread().join();
            }
            case "run" -> Pipeline.run(opts.getOrDefault("niche", ""), opts.getOrDefault("format", "short"),
                    Integer.parseInt(opts.getOrDefault("ideas", "1")), opts.get("languages"));
            case "list" -> {
                for (Store.Video v : Store.allVideos()) {
                    System.out.printf("%-28s %-6s %-15s %4s  %s%n", v.id(), v.format(), v.status(),
                            v.data().path("review").path("score").asText("-"), Pipeline.metadata(v).path("title").asText());
                }
            }
            case "approve" -> Pipeline.approve(arg(args), opts.get("privacy"));
            case "reject" -> Pipeline.reject(arg(args), opts.get("reason"));
            case "revise" -> Pipeline.revise(arg(args), require(opts, "feedback"));
            case "upload" -> Pipeline.upload(arg(args), opts.get("privacy"));
            case "auth" -> {
                YouTubeUploader.authorize();
                System.out.println("YouTube upload authorized.");
            }
            case "check" -> System.exit(check() ? 0 : 1);
            case "selftest" -> selftest(opts.get("language"), opts.get("format"));
            default -> {
                System.out.println(USAGE);
                System.exit(2);
            }
        }
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (int i = 1; i < args.length; i++) {
            if (args[i].startsWith("--")) {
                String key = args[i].substring(2);
                m.put(key, i + 1 < args.length && !args[i + 1].startsWith("--") ? args[++i] : "true");
            }
        }
        return m;
    }

    private static String arg(String[] args) {
        if (args.length < 2 || args[1].startsWith("--")) throw new IllegalArgumentException("Missing <videoId>");
        return args[1];
    }

    private static String require(Map<String, String> opts, String key) {
        String v = opts.get(key);
        if (v == null || v.isBlank()) throw new IllegalArgumentException("Missing --" + key);
        return v;
    }

    private static boolean check() {
        Config c = Config.get();
        boolean ok = true;
        ok &= line("FFmpeg", Files.exists(Ffmpeg.ffmpeg()), Ffmpeg.ffmpeg().toString());
        line("TTS engine", true, Tts.describe() + (Tts.engine().equals("sapi") ? " (Kokoro/Piper not found)" : ""));
        line("Word timing", WordTimer.enabled(), WordTimer.enabled() ? "whisper.cpp (exact karaoke sync)" : "estimated (run setup.ps1)");
        line("Music", !c.str("FREESOUND_API_KEY", "").isEmpty(), c.str("FREESOUND_API_KEY", "").isEmpty()
                ? "no FREESOUND_API_KEY -> assets/music only" : "Freesound CC0 by mood (MUSIC_SOURCE=" + c.str("MUSIC_SOURCE", "auto") + ")");
        line("yt-dlp", Files.exists(c.path("YTDLP_PATH", "tools/yt-dlp.exe")), "keyless search + transcripts");
        line("YouTube API key", YouTubeData.hasApiKey(), YouTubeData.hasApiKey() ? "set" : "not set -> using yt-dlp fallback");
        line("Stock footage key", StockFootage.available(), StockFootage.available() ? "set" : "not set -> AI images / gradients");
        line("AI images", AiImages.enabled(), !AiImages.enabled() ? "disabled (AI_IMAGES=false)"
                : AiImages.hasToken() ? "Pollinations key: " + c.str("IMAGE_MODEL", "zimage") + " (good for fruit stories)"
                : "Pollinations keyless (small 'sana' model, 1 img/45s) - add free POLLINATIONS_TOKEN for Story videos");
        line("Real motion (AI video)", com.ytagent.media.AiVideo.enabled(), com.ytagent.media.AiVideo.status());
        line("YouTube OAuth client", Files.exists(c.path("YOUTUBE_CLIENT_SECRET", "client_secret.json")),
                "needed only for auto-upload");
        line("Song generation", SongGen.enabled(), SongGen.status());

        System.out.println("\nVoices for CONTENT_LANGUAGES=" + c.str("CONTENT_LANGUAGES", "en") + ":");
        for (Lang l : Lang.parse(null)) {
            line(l.label(), !Tts.engine(l).equals("none"), Tts.describe(l)
                    + (WordTimer.enabled(l) ? ", whisper timing" : ", estimated timing") + ", font " + l.captionFont());
        }

        System.out.println("\nAI text providers (AI_PROVIDER=" + c.str("AI_PROVIDER", "ollama") + ", first working one is used):");
        boolean anyAi = false;
        for (String p : Ai.chain()) {
            if (!Ai.configured(p)) {
                line(p, false, "not configured - add its key to .env");
                continue;
            }
            try {
                String reply = Ai.call(p, "Reply with exactly: OK", "You are a health check.", false, 1, false);
                anyAi |= line(p, reply.toUpperCase().contains("OK"), Ai.describe(p) + " answered");
            } catch (RuntimeException e) {
                line(p, false, e.getMessage());
            }
        }
        ok &= anyAi;
        System.out.println(ok ? "\nReady." : "\nFix the items marked [X] (see README.md). At least one AI provider must work.");
        return ok;
    }

    private static boolean line(String name, boolean pass, String detail) {
        System.out.printf("[%s] %-22s %s%n", pass ? "OK" : "X ", name, detail);
        return pass;
    }

    /** Exercises TTS, visuals (stock/AI images) and the animated editor with a canned script (no LLM needed). */
    private static void selftest(String language, String format) throws Exception {
        if ("story".equals(format)) {
            storySelftest();
            return;
        }
        Path run = Store.newRun("selftest");
        ObjectNode idea = Json.object().put("title", "Self test");
        Store.Video video = Store.Video.create(run, "short", idea);
        JsonNode script = Json.parse("""
                {"title":"3 Tiny Habits That Change Everything #Shorts",
                 "description":"Self-test render.","tags":["habits","productivity"],
                 "thumbnail_text":"3 Tiny Habits","music_mood":"upbeat lofi",
                 "scenes":[
                  {"narration":"Most people fail at habits because they start too big.","visual_query":"sunrise city","image_prompt":"golden sunrise over a quiet modern city skyline, soft mist, wide angle","camera":"crash_zoom","on_screen_text":"Start tiny"},
                  {"narration":"Habit one: make your bed the moment you wake up.","visual_query":"bedroom morning","image_prompt":"neatly made bed in a bright minimalist bedroom, morning sunlight through curtains","camera":"pan_right","on_screen_text":"Habit 1"},
                  {"narration":"Habit two: drink a full glass of water before coffee.","visual_query":"glass of water","image_prompt":"close-up of a glass of water with condensation on a wooden kitchen table, morning light","camera":"handheld","on_screen_text":"Habit 2"},
                  {"narration":"Habit three: write down one thing you will finish today.","visual_query":"writing notebook","image_prompt":"hand writing in a notebook on a cozy desk with a warm lamp, top-down view","camera":"push_in","on_screen_text":"Habit 3"}
                 ]}""");
        video.data().set("script", script);
        video.save();
        Lang lang = Lang.of(language == null ? "en" : language);
        if (!lang.code().equals("en")) {
            String[][] t = SELFTEST_TEXT.get(lang.code());
            if (t == null) throw new IllegalArgumentException("selftest has sample text for: en, " + String.join(", ", SELFTEST_TEXT.keySet()));
            ObjectNode s = (ObjectNode) script;
            s.put("title", t[0][0]).put("thumbnail_text", t[0][1]);
            for (int i = 0; i < 4; i++) {
                ((ObjectNode) s.withArray("scenes").get(i)).put("narration", t[i + 1][0]).put("on_screen_text", t[i + 1][1]);
            }
            video.data().put("language", lang.code());
            video.save();
        }
        VideoGeneratorAgent.produceAssets(video, Config.get().format("short"), lang, null);
        VideoEditorAgent.run(video);
        video.setStatus("rejected", "selftest");
        System.out.println("Selftest video (" + lang.name() + "): " + video.file("final.mp4"));
    }

    /** Sample fruit-character mini drama (original) for `selftest --format story`. */
    private static void storySelftest() {
        Path run = Store.newRun("selftest-story");
        Store.Video video = Store.Video.create(run, "story", Json.object().put("title", "Story self test"));
        JsonNode script = Json.parse("""
                {"title":"Why Is Lemon Hiding The Cake? #Shorts","description":"Original AI fruit drama self-test. #aifruit #shorts",
                 "tags":["ai fruit","fruit drama","funny shorts"],"thumbnail_text":"WHERE'S THE CAKE?","music_mood":"playful suspense",
                 "characters":[
                  {"name":"Mom Apple","gender":"female","age":"adult","look":"shiny red apple head with a green leaf, big brown eyes, beige knitted cardigan, white top, dark jeans"},
                  {"name":"Lemon","gender":"male","age":"child","look":"bright yellow lemon head with small green leaf, freckles, blue hoodie, grey shorts, white sneakers"}],
                 "scenes":[
                  {"speaker":"Mom Apple","narration":"Lemon, did you see the birthday cake?","emotion":"suspicious","characters":["Mom Apple","Lemon"],"image_prompt":"cozy kitchen, Mom Apple holding an empty cake plate, Lemon standing by the fridge","camera":"crash_zoom"},
                  {"speaker":"Lemon","narration":"What cake? I was reading all day.","emotion":"nervous","characters":["Mom Apple","Lemon"],"image_prompt":"same kitchen, Lemon hiding hands behind his back, crumbs on his hoodie","camera":"push_in"},
                  {"speaker":"Mom Apple","narration":"Then why is there frosting on your nose?","emotion":"raising eyebrow","characters":["Mom Apple","Lemon"],"image_prompt":"close-up, Mom Apple leaning down pointing at Lemon's nose","camera":"handheld"},
                  {"speaker":"Lemon","narration":"That is... sunscreen. Yes, sunscreen.","emotion":"sweating","characters":["Lemon"],"image_prompt":"close-up of Lemon with a white smear on his nose, sweating","camera":"push_in"},
                  {"speaker":"Mom Apple","narration":"Open your bedroom door. Right now.","emotion":"stern","characters":["Mom Apple","Lemon"],"image_prompt":"hallway at night, Mom Apple marching to a closed bedroom door, Lemon blocking it","camera":"pan_right"},
                  {"speaker":"Mom Apple","narration":"Oh my... who are all these guests?!","emotion":"shocked","characters":["Mom Apple"],"image_prompt":"Mom Apple in a doorway, shocked, warm light and party balloons glowing inside the room","camera":"crash_zoom"}]}""");
        video.data().set("script", script);
        video.save();
        VideoGeneratorAgent.produceAssets(video, Config.get().format("story"), Lang.of("en"), null);
        VideoEditorAgent.run(video);
        video.setStatus("rejected", "selftest");
        System.out.println("Selftest story video: " + video.file("final.mp4"));
    }

    /** Sample Hindi/Telugu text for `selftest --language hi|te` (title+thumbnail, then 4 scenes: narration+on-screen). */
    private static final Map<String, String[][]> SELFTEST_TEXT = Map.of(
            "hi", new String[][]{
                    {"3 छोटी आदतें जो आपकी ज़िंदगी बदल देंगी #Shorts", "3 छोटी आदतें"},
                    {"ज़्यादातर लोग आदतों में फेल होते हैं, क्योंकि वे बहुत बड़ी शुरुआत करते हैं।", "छोटी शुरुआत करें"},
                    {"पहली आदत: उठते ही अपना बिस्तर ठीक करें।", "आदत 1"},
                    {"दूसरी आदत: कॉफी से पहले एक गिलास पानी पिएँ।", "आदत 2"},
                    {"तीसरी आदत: आज पूरा करने वाला एक काम लिख लें।", "आदत 3"}},
            "te", new String[][]{
                    {"3 చిన్న అలవాట్లు మీ జీవితాన్ని మార్చేస్తాయి #Shorts", "3 చిన్న అలవాట్లు"},
                    {"చాలా మంది అలవాట్లలో విఫలమవుతారు, ఎందుకంటే వారు చాలా పెద్దగా మొదలుపెడతారు.", "చిన్నగా మొదలుపెట్టండి"},
                    {"మొదటి అలవాటు: నిద్ర లేవగానే మీ మంచం సర్దండి.", "అలవాటు 1"},
                    {"రెండవ అలవాటు: కాఫీకి ముందు ఒక గ్లాసు నీళ్ళు తాగండి.", "అలవాటు 2"},
                    {"మూడవ అలవాటు: ఈరోజు పూర్తి చేసే ఒక పని రాసుకోండి.", "అలవాటు 3"}});
}
