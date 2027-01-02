# Installs the lifelike voice (Chatterbox Multilingual by Resemble AI, MIT) for Hermes into ~/.hermes/tts:
# its own uv, its own Python 3.12, PyTorch with CUDA 12.8 (needed for RTX 50 cards) and the chatterbox-tts package.
# EXPERIMENTAL: no program offers this voice, and it may be removed from Hermes again.
# Nothing outside that folder is touched. Hermes starts the voice itself once this folder is complete.
#
#   tools\install-chatterbox.ps1            install or repair
#   tools\install-chatterbox.ps1 -Check     only report what is there
param([switch] $Check)
# Not 'Stop': uv reports its progress on stderr, which Windows PowerShell would take for a failure.
$ErrorActionPreference = 'Continue'
$ProgressPreference = 'SilentlyContinue'
$tts = Join-Path $env:USERPROFILE '.hermes\tts'
$uvDir = Join-Path $tts 'uv'
$uv = Join-Path $uvDir 'uv.exe'
$venv = Join-Path $tts 'venv'
$python = Join-Path $venv 'Scripts\python.exe'
$env:UV_PYTHON_INSTALL_DIR = Join-Path $tts 'python'
$env:UV_CACHE_DIR = Join-Path $tts 'uv-cache'
$env:HF_HOME = Join-Path $tts 'huggingface'
# Hermes' own Python, not one that happens to be installed (the Microsoft Store one changes with its updates).
$env:UV_PYTHON_PREFERENCE = 'only-managed'

# The pinned uv build: astral-sh/uv 0.14.0 of 17.12.2026, checked against the release's SHA-256.
$uvUrl = 'https://github.com/astral-sh/uv/releases/download/0.14.0/uv-x86_64-pc-windows-msvc.zip'
$uvSha = '4599e5fcab7f4eb1c1524c2ead0a95f825971b5d32015cdc22477193b4b7e27f'

if ($Check) {
    "uv:      $(if (Test-Path $uv) { & $uv --version } else { 'missing' })"
    "python:  $(if (Test-Path $python) { & $python --version } else { 'missing' })"
    if (Test-Path $python) {
        & $python -c "import torch, chatterbox; print('torch:  ', torch.__version__, '| cuda', torch.cuda.is_available(), '|', torch.cuda.get_device_name(0) if torch.cuda.is_available() else '-')"
    }
    exit 0
}

New-Item -ItemType Directory -Force -Path $uvDir | Out-Null
if (-not (Test-Path $uv)) {
    $zip = Join-Path $uvDir 'uv.zip'
    & curl.exe -L --fail --silent --show-error -o $zip $uvUrl
    if ($LASTEXITCODE -ne 0) { throw "downloading uv failed with exit code $LASTEXITCODE" }
    $sum = (Get-FileHash $zip -Algorithm SHA256).Hash.ToLower()
    if ($sum -ne $uvSha) { Remove-Item $zip; throw "uv: checksum does not match the release ($sum)" }
    Expand-Archive -Path $zip -DestinationPath $uvDir -Force
    Remove-Item $zip
}
"uv $(& $uv --version)"

if (-not (Test-Path $python)) {
    & $uv venv --clear --python 3.12 $venv
    if ($LASTEXITCODE -ne 0) { throw "creating the Python environment failed with exit code $LASTEXITCODE" }
}

# chatterbox-tts 0.1.7 pins torch 2.6.0 for Python below 3.14; that build has no kernels for RTX 50 cards.
$overrides = Join-Path $tts 'overrides.txt'
Set-Content -Path $overrides -Encoding ascii -Value @('torch>=2.9,<2.10', 'torchaudio>=2.9,<2.10')
# setuptools below 81: Chatterbox's watermarker imports pkg_resources, which later setuptools no longer ship;
# without it the model fails to load with "'NoneType' object is not callable".
& $uv pip install --python $python --torch-backend cu128 --override $overrides 'chatterbox-tts==0.1.7' 'setuptools<81'
if ($LASTEXITCODE -ne 0) { throw "installation failed with exit code $LASTEXITCODE" }

& $python -c "import torch; print('torch', torch.__version__, 'cuda', torch.cuda.is_available(), torch.cuda.get_device_name(0) if torch.cuda.is_available() else '-')"
'INSTALL DONE'
