<#
  Builds the TinyASR (github.com/dkaraush/tinyasr, Apache-2.0) static libraries
  that the app's native code links against, for the Android ABIs we support.

  TinyASR is a zero-dependency Rust staticlib, so no C/NDK linker is needed here:
  `cargo build --target <abi>` emits libtinyasr.a directly. The app's own CMake
  (NDK clang) links those .a into the JNI library at APK build time.

  armeabi-v7a is intentionally NOT built: TinyASR's ARM SIMD path uses aarch64-only
  NEON inline assembly that does not assemble for 32-bit ARM. Local transcription is
  therefore available on arm64-v8a and x86_64 only (every current device is arm64).

  Requirements:
    - Rust >= 1.85 (edition 2024). Install the targets once:
        rustup target add aarch64-linux-android x86_64-linux-android
    - A checkout of tinyasr. By default this script expects it next to the fork at
      ..\..\tinyasr (i.e. E:\Claude\WaEnhancerX\tinyasr); override with -TinyasrSrc.

  Usage (from anywhere):
    pwsh fork\tools\build-tinyasr.ps1
    pwsh fork\tools\build-tinyasr.ps1 -TinyasrSrc E:\path\to\tinyasr
#>
param(
    [string]$TinyasrSrc = (Join-Path $PSScriptRoot "..\..\..\tinyasr")
)
$ErrorActionPreference = "Stop"

$dst = Join-Path $PSScriptRoot "..\app\src\main\cpp\tinyasr"
$abis = @{
    "aarch64-linux-android" = "arm64-v8a"
    "x86_64-linux-android"  = "x86_64"
}

if (-not (Test-Path (Join-Path $TinyasrSrc "Cargo.toml"))) {
    throw "TinyASR source not found at $TinyasrSrc. Clone it: git clone https://github.com/dkaraush/tinyasr"
}

Push-Location $TinyasrSrc
try {
    foreach ($target in $abis.Keys) {
        Write-Host "==> cargo build $target"
        cargo build --release --features c-api --target $target
        if ($LASTEXITCODE -ne 0) { throw "cargo build failed for $target" }
        $abiDir = Join-Path $dst ("lib\" + $abis[$target])
        New-Item -ItemType Directory -Force $abiDir | Out-Null
        Copy-Item (Join-Path $TinyasrSrc "target\$target\release\libtinyasr.a") $abiDir -Force
    }
    # Keep the C API headers in sync with the built libs.
    Copy-Item (Join-Path $TinyasrSrc "include\tinyasr.h") (Join-Path $dst "include") -Force
    Copy-Item (Join-Path $TinyasrSrc "include\tinylid.h") (Join-Path $dst "include") -Force
    Write-Host "Done. Libraries placed under $dst\lib\<abi>\libtinyasr.a"
}
finally {
    Pop-Location
}
