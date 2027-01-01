# YouTube Content Automation Agent (Java, 100% free stack)

[![build](https://github.com/KETAVAH-RAM/yt-automation-agent/actions/workflows/build.yml/badge.svg)](https://github.com/KETAVAH-RAM/yt-automation-agent/actions/workflows/build.yml)

Five agents produce **animated** YouTube **Shorts** and **long-form** videos end to end. Each video waits for your approval before it is uploaded. Every tool is free. For the AI text you can use local Ollama, free cloud tiers (Gemini, Groq, OpenRouter), or Claude if you already pay for it.

## Quick start (from GitHub)

On Windows 10/11 x64, in PowerShell:

```powershell
git clone https://github.com/KETAVAH-RAM/yt-automation-agent.git
cd yt-automation-agent
powershell -ExecutionPolicy Bypass -File .\setup.ps1   # downloads tools, a portable JDK and Maven, then builds (~2 GB)
notepad .env                                            # add free keys (optional)
.\yt.cmd check
.\yt.cmd serve                                          # http://localhost:8787
```

The downloaded tools (`tools\`), generated videos (`data\`) and secrets (`.env`, `client_secret.json`) are never committed.

```mermaid
flowchart LR
    A[1. Niche agent] --> B[2. Competitor agent] --> C[3. Video generator agent]
    C --> D[4. Video editor agent] --> E[5. Approval agent]
    E -- score below threshold --> C
    E --> F{You: dashboard}
    F -- approve --> G[YouTube upload]
    F -- revise with notes --> C
    F -- reject --> H[(archived)]
```

| # | Agent | What it does | Free resources |
|---|-------|--------------|----------------|
| 1 | Niche | The AI brainstorms sub-niches (Gemini can also search the web). The agent pulls live YouTube stats for each one, including median views, channel concentration and views-per-subscriber outliers. The AI then scores them and picks one. | YouTube Data API or yt-dlp |
| 2 | Competitor | Finds the top channels and their best videos and reads transcripts. The AI extracts hook, title and thumbnail patterns plus content gaps, then proposes video ideas. | YouTube Data API or yt-dlp, auto-captions |
| 3 | Video generator | Multi-pass script writer: 5 hook variants are scored and the best is chosen, then an outline, a draft, and a retention-editor rewrite. Each scene gets a camera move and an image prompt. Then it records a **Kokoro** voiceover with **exact word timings (whisper.cpp)** and adds visuals: stock video or AI images. | Kokoro TTS, whisper.cpp, Pexels/Pixabay, Pollinations.ai |
| 4 | Video editor | Adds **camera moves** (crash zoom, push in, pull out, pans, handheld shake, drift), **animated transitions** with a warm light-leak flash, film grain and vignette, **karaoke captions synced to the real speech**, pop-in titles, a progress bar, whoosh sound effects, mood-matched **CC0 music that ducks under the voice**, and a thumbnail. | FFmpeg, Freesound, Java2D |
| 5 | Approval | Runs technical checks. The AI reviews hook, pacing, factual risk, YouTube policy and SEO. A low score triggers an automatic rewrite. You make the final call. | Any AI provider |

## AI providers (free)

`AI_PROVIDER` in `.env` is a fallback chain. The first provider that is set up and answers is used:

```
AI_PROVIDER=ollama,gemini,groq,openrouter
```

| Provider | Cost | Setup |
|----------|------|-------|
| **Ollama** (local) | Free, offline | You install it yourself from <https://ollama.com>, then run `ollama pull qwen2.5:7b`. With 16 GB+ RAM, `qwen2.5:14b` or `gemma3:12b` write better scripts. Set `OLLAMA_MODEL`. |
| **Gemini** | Free tier | Key from <https://aistudio.google.com/apikey> → `GEMINI_API_KEY`. Also does web research. |
| **Groq** | Free tier | Key from <https://console.groq.com/keys> → `GROQ_API_KEY` |
| **OpenRouter** | Free `:free` models | Key from <https://openrouter.ai/keys> → `OPENROUTER_API_KEY` |
| Claude | Paid Pro/Max | Run `setup.ps1 -WithClaude`, then `claude-login.cmd`, and add `claude` to `AI_PROVIDER`. |

## Animation features (all free)

| Feature | Setting | Notes |
|---------|---------|-------|
| Natural voice | `TTS_ENGINE=kokoro`, `KOKORO_VOICE`, `KOKORO_SPEED` | Kokoro-82M runs offline on the CPU. Voices include `am_michael`, `am_fenrir`, `am_puck`, `af_heart`, `af_bella`, `bm_george` and `bf_emma`. If Kokoro fails, the app falls back to Piper, then the Windows voice. |
| Exact caption sync | `WORD_TIMESTAMPS=true` | whisper.cpp times every spoken word, and the timings are aligned onto the script text, so captions keep the exact script wording. |
| Pro script writing | `SCRIPT_PASSES=3` | Pass 1: hook variants and outline. Pass 2: draft. Pass 3: retention editor. Use `1` on slow local models. |
| Camera moves | per scene `camera` from the script | The values are `crash_zoom`, `push_in`, `pull_out`, `pan_left`, `pan_right`, `pan_up`, `handheld` and `drift`. They work on stills and stock video. |
| Cinematic look | `LIGHT_LEAKS`, `FILM_GRAIN`, `VIGNETTE` | Adds a warm exposure flash at every cut, plus grain and vignette. |
| Mood music + ducking | `MUSIC_SOURCE=auto`, `FREESOUND_API_KEY` | Picks a CC0 (public domain) track from Freesound that matches the script's `music_mood`. A sidechain compressor lowers the music whenever the voice speaks. |
| AI images per scene | `VISUAL_SOURCE=auto\|ai\|mixed\|stock\|none` | Pollinations.ai needs no key, but keyless use is limited to 1 image every 45 s (paced automatically). A free `POLLINATIONS_TOKEN` from <https://enter.pollinations.ai> removes the wait. |
| Scene transitions | `TRANSITIONS=auto` | Rotates slide, zoom, wipe, circle, radial and dissolve. Set one name such as `fade`, or `none`. |
| Karaoke captions | `CAPTION_STYLE=karaoke` | Each chunk pops in and the spoken word is highlighted in yellow. |
| Animated titles | always on | The scene's `on_screen_text` pops in. |
| Progress bar | `PROGRESS_BAR=short\|all\|none` | Retention booster for Shorts |
| Whoosh SFX | `SFX=true` | Synthesized with FFmpeg, so nothing is downloaded. |
| Background music | `FREESOUND_API_KEY` (free) or `assets\music\*.mp3` | Freesound tracks are CC0 only. Local files are used when there is no key. |

### Why not AI video generation (Higgsfield, Veo, Kling, Wan)?

These were researched in December 2026. None has a reliable free API, and this PC has no GPU and 8 GB of RAM, so local video models can't run:

- Pollinations video models are paid-only.
- Hugging Face's free GPU quota is about 5 minutes per day, roughly 2–4 clips.
- Veo, Kling and Hailuo offer free credits only in their web apps, not through an API.

The camera moves, transitions and film look above give a similar "moving shot" feel on the CPU. If you later get a GPU or a paid API, a video-clip source can be added as another `VISUAL_SOURCE`.

For the most "animated" look, set `VISUAL_SOURCE=ai`. For real-world footage, add a free `PEXELS_API_KEY` and keep `auto`.

## Hardware auto-tuning

Before `serve`, `run`, `revise`, `selftest` and `check`, the app detects the CPU, RAM, GPU (NVIDIA, AMD or Intel), working GPU video encoders and installed Ollama models. It then picks a tier. Run `.\yt.cmd hardware` to see the result; the dashboard header shows the tier too.

| Tier | Detected when | Ollama model (first one installed) | Other settings |
|------|---------------|-------------------------------------|----------------|
| **low** | no GPU and less than 12 GB RAM (this VM) | `qwen2.5:3b` | 8K context, 2 script passes, CPU encoder, 1 render job |
| **mid** | 4 GB+ VRAM, or 12 GB+ RAM | `qwen2.5:7b`, `llama3.1:8b` | 16K context, 3 passes, `small.en` whisper |
| **high** | 8 GB+ VRAM (e.g. RTX 3060 12 GB, even with 8 GB system RAM), or 32 GB+ RAM | `qwen2.5:14b`, `gemma3:12b` | 32K context, GPU encoding, parallel scene rendering |
| **ultra** | 16 GB+ VRAM | `qwen2.5:32b`, `gemma3:27b` | as high |

- **Ollama model:** if the recommended model isn't installed, the best installed one is used, and the log shows the `ollama pull` command to run. Ollama itself uses the GPU automatically.
- **GPU encoding:** NVENC, Quick Sync or AMF is used only if a test encode succeeds. If it fails during a render, the app switches to `libx264` automatically.
- **Your settings win:** any value you pin in `.env` replaces the automatic choice. Leave a value blank or `auto` to let the hardware decide, or set `HARDWARE_PROFILE=low|mid|high|ultra` to force a tier.

## Moving to another PC

The folder is self-contained and uses relative paths, so you can copy it to any **Windows 10/11 x64** PC, on any drive or path:

1. Copy the whole `ytautomation` folder. You can skip `.m2`, `.tmp` and `data\cache`.
2. On the new PC, run `.\yt.cmd check`. The bundled Java in `tools\jre` and the prebuilt `target\ytagent.jar` mean you don't need to install Java or Maven.
3. Optionally run `setup.ps1` once. It adds the better whisper model on stronger PCs and rebuilds if Maven is present.
4. Install Ollama there if you want local AI, then run `.\yt.cmd hardware` to see which model to pull.

**You get the same pipeline and the same quality or better.** A stronger PC renders faster and uses a bigger model, so scripts improve. Every run is still unique, because the AI writing and the images vary.

Re-authorize these per PC if needed:
- `client_secret.json` and `data\youtube-oauth` (YouTube login) are copied with the folder and keep working.
- Claude login lives in `.claude-home`.
- Keys in `.env` travel with the folder. Keep it private.

Not supported: macOS and Linux, because `tools\` contains Windows binaries.

## Multiple languages (English, Hindi, Telugu, Punjabi + 12 more)

Pick languages in the dashboard's **Languages** picker, or use `--languages en,hi,te,pa` on the CLI. The **first language is the original**. Each other language gets its own video: the same idea and visuals, with an adapted (not literal) script in the native script, a native voice and native captions. Each version is reviewed and approved separately, and the dashboard links the versions together.

| Language | Voice (free) | Captions |
|----------|--------------|----------|
| English | Kokoro offline (`KOKORO_VOICE`) | whisper `base.en`, exact word sync |
| Hindi | Gemini TTS if `GEMINI_API_KEY` is set, else offline Piper `hi_IN-pratham` | whisper multilingual, Nirmala UI font |
| Telugu | Gemini TTS, else offline Piper `te_IN-venkatesh` | same |
| Punjabi, Tamil, Bengali, Marathi, Gujarati, Kannada, Malayalam, Spanish, French, German, Portuguese, Arabic, Japanese | Gemini TTS (free key required) | same |

- Set the default languages with `CONTENT_LANGUAGES=en,hi,te` in `.env`.
- `TTS_INDIC_ENGINE=piper` forces the offline voices. `GEMINI_TTS_VOICE` (or a per-language `GEMINI_TTS_VOICE_TE`) picks the Gemini voice.
- Gemini voices a whole video in one request, then splits it at natural pauses, to save free-tier quota.
- Small whisper models sometimes write Hindi in Urdu script. In that case caption timing comes from whisper's word positions instead of text matching.
- Test without an AI key: `.\yt.cmd selftest --language hi` (or `te`).

## AI fruit drama Stories (🍎 Story format)

This makes Shorts like the viral "AI fruit family" videos: Pixar-style characters with fruit or vegetable heads act out an original dialogue drama that ends on a cliffhanger.

- **Script:** the AI writes a cast (2–4 characters with a fixed look, such as "shiny red apple head, beige cardigan"), 16–24 short emotional lines and a cliffhanger ending.
- **Voices:** each character gets its own voice (Kokoro for English, Gemini for other languages). Children and teens are pitched higher, so even the single offline Hindi/Telugu voice sounds like different people.
- **Images:** every shot repeats each visible character's exact look and uses one seed per video, so characters stay as consistent as a text-to-image model allows.
- **Edit:** quick hard cuts with camera moves (crash zoom on shocks), one big word at a time in the center with a color per speaker, and suspense music ducked under the voices.
- Works in every language (`--languages en,hi,te`), and is reviewed and approved like other videos.
- Pick **🍎 Story** in the dashboard, or run `.\yt.cmd run --format story --niche "family drama"`. To test without an AI key, run `.\yt.cmd selftest --format story`.

> **Important:** get a free key at <https://enter.pollinations.ai/keys> and set `POLLINATIONS_TOKEN`. Without it, the image service only runs a small model that draws humans instead of fruit-headed characters, and it waits 45 s per image. With the key the app uses **Z-Image Turbo** (`IMAGE_MODEL`), which follows these prompts and has no wait.

Stories and characters are original. Don't copy other creators' plots or characters.

## AI songs (ACE-Step 1.5, GPU PCs)

The **Song** format makes an original song Short:
1. The AI writes lyrics in your language plus style tags, such as "telugu folk pop, dholak, flute, energetic male vocals".
2. **ACE-Step 1.5** sings it. It's open source, free for commercial use and covers 50+ languages.
3. The track is cut into one scene per lyric section, with animated visuals and lyric captions.

Other languages get natively rewritten lyrics, not translations.

- **Needs** an NVIDIA GPU with 4 GB+ VRAM, git and about 15 GB of disk. Install once with `powershell -ExecutionPolicy Bypass -File .\setup-songs.ps1`.
- The hardware check turns songs on automatically on such PCs (`SONGS_ENABLED=auto`). The app starts the ACE-Step server on demand; the first song downloads about 10 GB of models.
- **On a PC without a GPU** the Song button is locked, because ACE-Step is far too slow on a CPU.
- Uploads are labeled as AI-generated. Review lyrics for originality before publishing.

## Setup (Windows, one time)

You don't need to install Java or Maven: `setup.ps1` downloads a portable Java 21 into `tools\jre`.

```powershell
powershell -ExecutionPolicy Bypass -File .\setup.ps1   # downloads FFmpeg, yt-dlp, Piper into .\tools and builds
# install Ollama yourself, then:  ollama pull qwen2.5:7b      (and/or add a free Gemini/Groq key to .env)
.\yt.cmd check
.\yt.cmd selftest      # renders a sample animated Short (no LLM needed)
.\yt.cmd serve         # dashboard: http://localhost:8787
```

### Other free keys (`.env`, all optional)

| Key | Get it at | Without it |
|-----|-----------|-----------|
| `YOUTUBE_API_KEY` | [Google Cloud Console](https://console.cloud.google.com/): enable **YouTube Data API v3**, then create an API key | yt-dlp is used instead, with no subscriber counts. |
| `PEXELS_API_KEY` / `PIXABAY_API_KEY` | Pexels paused new keys in Sep 2026; Pixabay may not issue them either. Existing keys still work. | AI images (the default) |
| `client_secret.json` | Google Cloud: **OAuth client ID** of type **Desktop app**. Add yourself as a test user, then run `.\yt.cmd auth` once. | You can approve, but uploading fails. |

## Usage

**Dashboard:** run `.\yt.cmd serve`, then enter a niche (or leave it blank to auto-discover one), choose a format and click **Run agents**. When a video reaches *pending review*, you can:

- watch it and read the approval agent's review
- edit the title, description and tags
- **Approve & upload**, **Revise & re-render** with your notes, or **Reject**

The header shows which AI chain is active.

**CLI:**

```powershell
.\yt.cmd run --niche "personal finance" --format both --ideas 1
.\yt.cmd list
.\yt.cmd approve short-20261229-101500-ab12 --privacy unlisted
.\yt.cmd revise  long-20261229-101500-cd34 --feedback "Stronger hook, cut scene 4"
.\yt.cmd reject  short-... --reason "off-brand"
```

Uploads default to **private**. Every upload is marked `containsSyntheticMedia=true`, as YouTube requires for AI voice and images.

## Output

Files are written to `data\runs\<run>\`:

```
run.json                    niche research + competitor analysis + ideas
videos\<id>\video.json      status, script, assets, review, history
videos\<id>\final.mp4       the video (1080x1920 Shorts / 1920x1080 long)
videos\<id>\thumbnail.jpg
videos\<id>\captions.ass
```

## Project layout

```
src/main/java/com/ytagent/
  App.java, Pipeline.java       CLI + orchestration (auto-revision, approve/upload)
  agents/                       the 5 agents
  ai/                           provider chain: Ollama, Gemini, Groq/OpenRouter (OpenAI-compatible)
  claude/Claude.java            optional Claude Code CLI provider
  youtube/                      Data API + yt-dlp research, OAuth uploader
  media/                        TTS, stock footage, AI images, FFmpeg, captions, thumbnail
  web/Dashboard.java            local approval dashboard (JDK HttpServer)
src/main/resources/web/index.html
```

Run the tests with `mvn test`.

## Timing and limits

- **AI calls:** a Short uses about 7 AI calls: 2 for niche research, 1 for competitors, 3 for the script and 1 for the review. On this 8 GB, CPU-only PC, Ollama is slow, taking several minutes per call with a 7B model. Use `qwen2.5:3b`, set `SCRIPT_PASSES=1`, or put a free `gemini` key first for fast, high-quality scripts.
- **Voice and timing:** Kokoro takes about 10–15 s per scene and whisper about 3–5 s per scene on this CPU.
- **Keyless AI images:** at 45 s each, a Short with 6 scenes takes about 4–5 minutes, and long-form takes 15–25 minutes. A free Pollinations token removes this wait.
- **Rendering on CPU:** about 1–2 minutes for a Short and about 5–15 minutes for long-form, because zoom and pan rendering is CPU heavy.
- **Disk:** the Maven repo, temp files and caches all live in this folder because drive C: is nearly full.
- **Policy:** YouTube restricts "reused or repetitive" content. Review scripts, add your own perspective, and don't mass-upload unedited output.

## Troubleshooting

| Symptom | Fix |
|---------|-----|
| `Ollama is not reachable` | Start the Ollama app (or run `ollama serve`), then `ollama pull <OLLAMA_MODEL>`. |
| `Ollama model ... is missing` | `ollama pull qwen2.5:7b` |
| Scripts are weak or JSON is invalid | Use a bigger Ollama model, or put `gemini` first in `AI_PROVIDER`. |
| Robotic voice | Kokoro or Piper is missing. Re-run `setup.ps1`, and check that `TTS_ENGINE=kokoro`. |
| Captions slightly off | Make sure `.\yt.cmd check` shows "Word timing: whisper.cpp". |
| `free tier pacing: waiting ...` | This is normal for keyless Pollinations. Add `POLLINATIONS_TOKEN` to skip it. |
| `CERTIFICATE_VERIFY_FAILED` from yt-dlp | Re-run `setup.ps1` to refresh `tools\ca-bundle.pem`. |
| `quotaExceeded` | The YouTube API daily quota is used up. Remove `YOUTUBE_API_KEY` to fall back to yt-dlp. |
| Thumbnail not set | Custom thumbnails require a phone-verified channel. The upload itself still succeeds. |

## License

Copyright (c) 2026 KETAVAH-RAM. All rights reserved. No license is granted to use, copy, modify or distribute this code without permission.

Third-party tools downloaded by `setup.ps1` (FFmpeg, Kokoro, whisper.cpp, Piper, Temurin, Maven) and generated media keep their own licenses.
