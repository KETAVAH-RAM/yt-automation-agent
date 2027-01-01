# One-time setup: downloads free tools into .\tools (nothing is installed system-wide)
# and builds the Java app. Re-run safely; existing files are skipped.
# Ollama is NOT downloaded here: install it yourself from https://ollama.com.
param([switch]$WithClaude)
$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$tools = Join-Path $root "tools"
$tmp = Join-Path $root ".tmp"
New-Item -ItemType Directory -Force $tools, $tmp | Out-Null

function Get-File($url, $out) {
    if (Test-Path $out) { Write-Host "  exists: $out"; return }
    Write-Host "  downloading $url"
    # --ssl-no-revoke works behind TLS-inspecting corporate proxies
    curl.exe --ssl-no-revoke -fSL --retry 3 -o "$out.part" $url
    if ($LASTEXITCODE -ne 0) { throw "Download failed: $url" }
    Move-Item -Force "$out.part" $out
}

Write-Host "[1/7] FFmpeg"
$ffmpeg = Join-Path $tools "ffmpeg\bin\ffmpeg.exe"
if (-not (Test-Path $ffmpeg)) {
    $zip = Join-Path $tmp "ffmpeg.zip"
    Get-File "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip" $zip
    $extract = Join-Path $tmp "ffmpeg"
    New-Item -ItemType Directory -Force $extract | Out-Null
    tar.exe -xf $zip -C $extract
    $dir = Get-ChildItem $extract -Directory | Select-Object -First 1
    Move-Item -Force $dir.FullName (Join-Path $tools "ffmpeg")
    Remove-Item -Force $zip
}

Write-Host "[2/7] yt-dlp (keyless search fallback + transcripts)"
Get-File "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp.exe" (Join-Path $tools "yt-dlp.exe")
# yt-dlp bundles its own CA list; export the Windows trust store so it also works behind corporate proxies.
$sb = New-Object System.Text.StringBuilder
$certs = @(Get-ChildItem Cert:\LocalMachine\Root) + @(Get-ChildItem Cert:\CurrentUser\Root) + @(Get-ChildItem Cert:\LocalMachine\CA)
foreach ($c in ($certs | Sort-Object Thumbprint -Unique)) {
    [void]$sb.AppendLine("-----BEGIN CERTIFICATE-----")
    [void]$sb.AppendLine([Convert]::ToBase64String($c.RawData, 'InsertLineBreaks'))
    [void]$sb.AppendLine("-----END CERTIFICATE-----")
}
[IO.File]::WriteAllText((Join-Path $tools "ca-bundle.pem"), $sb.ToString())

Write-Host "[3/7] Piper neural TTS + voice"
$piper = Join-Path $tools "piper\piper.exe"
if (-not (Test-Path $piper)) {
    $zip = Join-Path $tmp "piper.zip"
    Get-File "https://github.com/rhasspy/piper/releases/download/2023.11.14-2/piper_windows_amd64.zip" $zip
    tar.exe -xf $zip -C $tools
    Remove-Item -Force $zip
}
$voices = Join-Path $tools "piper\voices"
New-Item -ItemType Directory -Force $voices | Out-Null
$voice = "https://huggingface.co/rhasspy/piper-voices/resolve/main/en/en_US/ryan/high/en_US-ryan-high.onnx"
Get-File $voice (Join-Path $voices "en_US-ryan-high.onnx")
Get-File "$voice.json" (Join-Path $voices "en_US-ryan-high.onnx.json")
# Offline Hindi + Telugu voices (Punjabi and other languages use the free Gemini TTS key instead).
$pv = "https://huggingface.co/rhasspy/piper-voices/resolve/main"
foreach ($v in @("hi/hi_IN/pratham/medium/hi_IN-pratham-medium", "te/te_IN/venkatesh/medium/te_IN-venkatesh-medium")) {
    $n = Split-Path $v -Leaf
    Get-File "$pv/$v.onnx" (Join-Path $voices "$n.onnx")
    Get-File "$pv/$v.onnx.json" (Join-Path $voices "$n.onnx.json")
}

Write-Host "[4/7] Kokoro TTS (sherpa-onnx) + whisper.cpp word timing"
$sherpaExe = Get-ChildItem (Join-Path $tools "sherpa") -Recurse -Filter sherpa-onnx-offline-tts.exe -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $sherpaExe) {
    $arc = Join-Path $tmp "sherpa.tar.bz2"
    Get-File "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-v2.0.3-win-x64-shared-MD-Release.tar.bz2" $arc
    New-Item -ItemType Directory -Force (Join-Path $tools "sherpa") | Out-Null
    tar.exe -xjf $arc -C (Join-Path $tools "sherpa"); Remove-Item -Force $arc
}
if (-not (Test-Path (Join-Path $tools "kokoro\kokoro-multi-lang-v1_0\model.onnx"))) {
    $arc = Join-Path $tmp "kokoro.tar.bz2"
    Get-File "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-multi-lang-v1_0.tar.bz2" $arc
    New-Item -ItemType Directory -Force (Join-Path $tools "kokoro") | Out-Null
    tar.exe -xjf $arc -C (Join-Path $tools "kokoro"); Remove-Item -Force $arc
}
if (-not (Test-Path (Join-Path $tools "whisper\Release\whisper-cli.exe"))) {
    $zip = Join-Path $tmp "whisper.zip"
    Get-File "https://github.com/ggml-org/whisper.cpp/releases/download/b5454/whisper-bin-x64.zip" $zip
    New-Item -ItemType Directory -Force (Join-Path $tools "whisper") | Out-Null
    tar.exe -xf $zip -C (Join-Path $tools "whisper"); Remove-Item -Force $zip
}
Get-File "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.en.bin" (Join-Path $tools "whisper\ggml-base.en.bin")
# Multilingual model for Hindi/Telugu/Punjabi/... caption timing.
Get-File "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.bin" (Join-Path $tools "whisper\ggml-base.bin")
# Stronger PCs (12 GB+ RAM or a dedicated GPU) also get the more accurate small.en model; the app picks it automatically.
$ramGb = [math]::Round((Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory / 1GB)
$hasGpu = [bool](Get-Command nvidia-smi -ErrorAction SilentlyContinue) -or [bool](Get-CimInstance Win32_VideoController | Where-Object { $_.Name -match 'Radeon|AMD|GeForce|RTX|Arc' })
if ($ramGb -ge 12 -or $hasGpu) {
    Get-File "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small.en.bin" (Join-Path $tools "whisper\ggml-small.en.bin")
    Get-File "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small.bin" (Join-Path $tools "whisper\ggml-small.bin")
}

Write-Host "[5/7] Portable Java 21 (so this folder runs on any Windows x64 PC without installing Java)"
if (-not (Test-Path (Join-Path $tools "jre\bin\java.exe"))) {
    $zip = Join-Path $tmp "jre.zip"
    Get-File "https://api.adoptium.net/v3/binary/latest/21/ga/windows/x64/jre/hotspot/normal/eclipse" $zip
    $x = Join-Path $tmp "jre-x"
    New-Item -ItemType Directory -Force $x | Out-Null
    tar.exe -xf $zip -C $x
    Move-Item (Get-ChildItem $x -Directory | Select-Object -First 1).FullName (Join-Path $tools "jre")
    Remove-Item -Recurse -Force $zip, $x
}

Write-Host "[6/7] Claude Code CLI (optional, only for AI_PROVIDER=claude with a paid plan)"
if ($WithClaude) {
    $claudeDir = Join-Path $tools "claude"
    New-Item -ItemType Directory -Force $claudeDir | Out-Null
    $bucket = "https://storage.googleapis.com/claude-code-dist-86c565f3-f756-42ad-8dfa-d59b1c096819/claude-code-releases"
    Get-File "$bucket/$((curl.exe --ssl-no-revoke -fsSL $bucket/latest).Trim())/win32-x64/claude.exe" (Join-Path $claudeDir "claude.exe")
} else {
    Write-Host "  skipped (run setup.ps1 -WithClaude to download it)"
}

Write-Host "[7/7] Building Java app"
Push-Location $root
try {
    $mvn = Get-Command mvn -ErrorAction SilentlyContinue
    $javac = Get-Command javac -ErrorAction SilentlyContinue
    $javacOk = $false
    if ($javac) { $javacOk = ((& javac -version 2>&1) -join "") -match 'javac (2[1-9]|[3-9]\d)' }
    if (-not ($mvn -and $javacOk)) {
        # Fresh clone without a build toolchain: fetch a portable JDK 21 + Maven into tools\ (nothing installed system-wide).
        $jdk = Join-Path $tools "jdk"
        if (-not (Test-Path (Join-Path $jdk "bin\javac.exe"))) {
            $zip = Join-Path $tmp "jdk.zip"
            Get-File "https://api.adoptium.net/v3/binary/latest/21/ga/windows/x64/jdk/hotspot/normal/eclipse" $zip
            $x = Join-Path $tmp "jdk-x"
            New-Item -ItemType Directory -Force $x | Out-Null
            tar.exe -xf $zip -C $x
            Move-Item (Get-ChildItem $x -Directory | Select-Object -First 1).FullName $jdk
            Remove-Item -Recurse -Force $zip, $x
        }
        $mvnHome = Join-Path $tools "maven"
        if (-not (Test-Path (Join-Path $mvnHome "bin\mvn.cmd"))) {
            $zip = Join-Path $tmp "maven.zip"
            Get-File "https://archive.apache.org/dist/maven/maven-3/3.9.10/binaries/apache-maven-3.9.10-bin.zip" $zip
            $x = Join-Path $tmp "maven-x"
            New-Item -ItemType Directory -Force $x | Out-Null
            tar.exe -xf $zip -C $x
            Move-Item (Get-ChildItem $x -Directory | Select-Object -First 1).FullName $mvnHome
            Remove-Item -Recurse -Force $zip, $x
        }
        $env:JAVA_HOME = $jdk
        $env:PATH = (Join-Path $jdk "bin") + ";" + (Join-Path $mvnHome "bin") + ";" + $env:PATH
    }
    & mvn -q -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw "Maven build failed" }
} finally { Pop-Location }

if (-not (Test-Path (Join-Path $root ".env"))) { Copy-Item (Join-Path $root ".env.example") (Join-Path $root ".env") }
Write-Host ""
Write-Host "Done. Next steps:"
Write-Host "  1. Install Ollama yourself (https://ollama.com); .\yt.cmd hardware shows which model to pull for this PC"
Write-Host "     and/or add a free GEMINI_API_KEY / GROQ_API_KEY / OPENROUTER_API_KEY to .env"
Write-Host "  2. .\yt.cmd check"
Write-Host "  3. .\yt.cmd serve            (dashboard at http://localhost:8787)"
