# MVP Launcher mobil – Android APK build.
#
# 1. A Rust hidat (android-bridge) lefordítja mindhárom támogatott ABI-ra a
#    cargo-ndk-val, és az app/src/main/jniLibs/<ABI>/libandroid_bridge.so alá teszi.
# 2. A Kotlin héjat Gradle-lel APK-vá csomagolja (debug build).
#
# Használat (a repó gyökeréből):
#   pwsh -File build-android.ps1
#   pwsh -File build-android.ps1 -SkipRust   # csak a Kotlin/APK újraépítése
#
# Eredmény: android/app/build/outputs/apk/debug/app-debug.apk

param(
    [switch]$SkipRust
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
Set-Location $root

$abis = @('x86_64', 'armeabi-v7a', 'arm64-v8a')

if (-not $SkipRust) {
    Write-Host '==> Rust híd fordítása (cargo ndk)...' -ForegroundColor Cyan
    $ndkArgs = @('ndk')
    foreach ($abi in $abis) { $ndkArgs += @('-t', $abi) }
    $ndkArgs += @('-o', 'android/app/src/main/jniLibs', 'build', '--release', '-p', 'android-bridge')
    & cargo @ndkArgs
    if ($LASTEXITCODE -ne 0) { throw "cargo ndk sikertelen (exit $LASTEXITCODE)" }
}

foreach ($abi in $abis) {
    $so = Join-Path $root "android/app/src/main/jniLibs/$abi/libandroid_bridge.so"
    if (-not (Test-Path $so)) { throw "Hiányzik a natív könyvtár: $so" }
    Write-Host ("    {0,-14} {1,10:N0} B  {2}" -f $abi, (Get-Item $so).Length, $so.Substring($root.Length + 1))
}

Write-Host '==> APK összeállítása (Gradle)...' -ForegroundColor Cyan
Push-Location (Join-Path $root 'android')
try {
    & .\gradlew.bat --no-daemon assembleDebug
    if ($LASTEXITCODE -ne 0) { throw "Gradle build sikertelen (exit $LASTEXITCODE)" }
} finally {
    Pop-Location
}

$apk = Join-Path $root 'android/app/build/outputs/apk/debug/app-debug.apk'
if (Test-Path $apk) {
    Write-Host ("==> Kész: {0} ({1:N0} B)" -f $apk, (Get-Item $apk).Length) -ForegroundColor Green
} else {
    throw "Nem található az APK: $apk"
}
