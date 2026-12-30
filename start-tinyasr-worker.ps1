$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$exe = Join-Path $root "worker\target\release\sqdasr-worker.exe"
if (-not (Test-Path $exe)) {
    Write-Host "[sqdasr] Worker binary not built yet. Building release..." -ForegroundColor Yellow
    Push-Location (Join-Path $root "worker")
    cargo build --release
    Pop-Location
}
& $exe @args
