# Build QuietNext's wasm32 binary from the desktop source and stage it for the
# APK (web/ holds the bindgen output + fonts + index.html; android/assets is a
# copy of web/ served by the WebView).
#   prerequisites: rustup target add wasm32-unknown-unknown
#                  cargo install wasm-bindgen-cli --version 0.2.129
#                  LLVM (clang) on PATH, e.g. C:\Program Files\LLVM\bin
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$src  = Join-Path (Split-Path -Parent $here) 'QuietNext-src'
if (-not (Test-Path $src)) { $src = 'C:\Users\96302\Documents\QuietNext-src' }
$web  = Join-Path $here 'web'
$assets = Join-Path $here 'android\assets'

$llvm = 'C:\Program Files\LLVM\bin'
if (Test-Path (Join-Path $llvm 'clang.exe')) { $env:Path = "$llvm;$env:Path" }

$bindgen = Join-Path $env:USERPROFILE '.cargo\bin\wasm-bindgen.exe'
if (-not (Test-Path $bindgen)) { throw "wasm-bindgen-cli not found: $bindgen" }

Push-Location $src
try {
    Write-Host '== cargo build (wasm32, web profile) =='
    cargo build --profile web --target wasm32-unknown-unknown --bin QuietNext
    if ($LASTEXITCODE -ne 0) { throw "cargo build failed ($LASTEXITCODE)" }

    Write-Host '== wasm-bindgen =='
    New-Item -ItemType Directory -Force -Path $web | Out-Null
    & $bindgen --target web --no-typescript --out-dir $web target\wasm32-unknown-unknown\web\QuietNext.wasm
    if ($LASTEXITCODE -ne 0) { throw "wasm-bindgen failed ($LASTEXITCODE)" }

    Write-Host '== stage assets =='
    if (-not (Test-Path (Join-Path $web 'fonts'))) {
        Copy-Item -Recurse (Join-Path $src 'web\fonts') (Join-Path $web 'fonts')
    }
    if (-not (Test-Path (Join-Path $web 'index.html'))) {
        Copy-Item (Join-Path $here 'index.html') (Join-Path $web 'index.html') -ErrorAction SilentlyContinue
    }
    if (Test-Path $assets) { Remove-Item $assets -Recurse -Force }
    Copy-Item -Recurse $web $assets
    Write-Host "wasm: $([math]::Round((Get-Item (Join-Path $web 'QuietNext_bg.wasm')).Length/1MB,2)) MB"
} finally { Pop-Location }
