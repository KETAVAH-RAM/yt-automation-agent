# Optional: installs ACE-Step 1.5 (free, open-source song generation with vocals, 50+ languages)
# into .\tools\acestep. Needs an NVIDIA GPU with 4 GB+ VRAM (6 GB+ recommended), git and ~15 GB of disk.
# The YouTube app starts the ACE-Step API server automatically when a Song video is requested.
param([switch]$Force)
$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$dir = Join-Path $root "tools\acestep"

$gpu = $null
if (Get-Command nvidia-smi -ErrorAction SilentlyContinue) {
    $gpu = (& nvidia-smi --query-gpu=name,memory.total --format=csv,noheader,nounits | Select-Object -First 1)
}
if (-not $gpu -and -not $Force) {
    Write-Host "No NVIDIA GPU found. ACE-Step would be far too slow on CPU."
    Write-Host "Run on a PC with an NVIDIA GPU, or use -Force to install anyway (AMD users: see ACE-Step docs for ROCm)."
    exit 1
}
if ($gpu) { Write-Host "GPU: $gpu" }
if (-not (Get-Command git -ErrorAction SilentlyContinue)) { throw "git is required (https://git-scm.com)" }

if (-not (Test-Path (Join-Path $dir "start_api_server.bat"))) {
    git clone --depth 1 https://github.com/ACE-Step/ACE-Step-1.5.git $dir
    if ($LASTEXITCODE -ne 0) { throw "git clone failed" }
}

# uv is ACE-Step's package manager; keep it inside tools\ when it is not installed system-wide.
if (-not (Get-Command uv -ErrorAction SilentlyContinue)) {
    $env:UV_INSTALL_DIR = Join-Path $root "tools\uv"
    powershell -ExecutionPolicy ByPass -c "irm https://astral.sh/uv/install.ps1 | iex"
    $env:PATH = $env:UV_INSTALL_DIR + ";" + $env:PATH
}
$env:UV_CACHE_DIR = Join-Path $root ".tmp\uv-cache"
Push-Location $dir
try {
    uv sync
    if ($LASTEXITCODE -ne 0) { throw "uv sync failed" }
} finally { Pop-Location }

Write-Host ""
Write-Host "ACE-Step installed. Models (~10 GB) download on the first song."
Write-Host "Restart the dashboard; the hardware check enables Songs automatically on this GPU."
Write-Host "To force it on other hardware set SONGS_ENABLED=true in .env."
