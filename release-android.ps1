param(
    [Parameter(Mandatory=$true)]
    [string]$Version,
    [switch]$SkipRust
)

$ErrorActionPreference = "Stop"
$Repo = "Gabix-lab/MVPLauncherMobile"
$gradlePath = "android/app/build.gradle.kts"
$apkPath = "android/app/build/outputs/apk/debug/app-debug.apk"
$assetName = "MVPLauncherMobile-v$Version.apk"

if ($Version -notmatch '^\d+\.\d+\.\d+$') {
    Write-Host "HIBA: Rossz verzio formatum! Hasznalj: 0.0.1 (X.Y.Z)" -ForegroundColor Red
    Write-Host "Pelda: .\release-android.ps1 -Version 0.0.1" -ForegroundColor Yellow
    exit 1
}

if (-not (Get-Command gh -ErrorAction SilentlyContinue)) {
    Write-Host "HIBA: gh CLI nincs telepitve! Futtasd: winget install --id GitHub.cli" -ForegroundColor Red
    exit 1
}

$ghUser = (gh api user --jq .login 2>$null)
if ($LASTEXITCODE -ne 0 -or -not $ghUser) {
    Write-Host "HIBA: gh nincs bejelentkezve! Futtasd: gh auth login" -ForegroundColor Red
    exit 1
}
Write-Host "Bejelentkezett GitHub fiok: $ghUser" -ForegroundColor Green

$existingTag = git tag -l "v$Version"
if ($existingTag) {
    Write-Host "HIBA: A v$Version tag mar letezik!" -ForegroundColor Red
    Write-Host "Torles: git tag -d v$Version ; git push origin :refs/tags/v$Version" -ForegroundColor Yellow
    exit 1
}

Write-Host ""
Write-Host "MVP Launcher Mobile v$Version kiadasa indul..." -ForegroundColor Cyan
Write-Host ""

Write-Host "Verzioszam frissitese a build.gradle.kts-ben..." -ForegroundColor Yellow
$gradle = Get-Content $gradlePath -Raw
if ($gradle -notmatch 'versionName\s*=\s*"[^"]+"') {
    Write-Host "HIBA: Nem talalhato a versionName a $gradlePath fajlban!" -ForegroundColor Red
    exit 1
}
$gradle = $gradle -replace 'versionName\s*=\s*"[^"]+"', ('versionName = "' + $Version + '"')
Set-Content -Path $gradlePath -Value $gradle -NoNewline

Write-Host "APK buildelese..." -ForegroundColor Yellow
$buildArgs = @('-File', (Join-Path $PWD 'build-android.ps1'))
if ($SkipRust) { $buildArgs += '-SkipRust' }
& pwsh @buildArgs
if ($LASTEXITCODE -ne 0) {
    Write-Host "HIBA: A build sikertelen!" -ForegroundColor Red
    exit 1
}
if (-not (Test-Path $apkPath)) {
    Write-Host "HIBA: Nem talalhato az APK: $apkPath" -ForegroundColor Red
    exit 1
}

$releaseDir = Join-Path $PWD 'releases'
New-Item -ItemType Directory -Path $releaseDir -Force | Out-Null
$assetPath = Join-Path $releaseDir $assetName
Copy-Item $apkPath $assetPath -Force
$sha = (Get-FileHash $assetPath -Algorithm SHA256).Hash
$size = (Get-Item $assetPath).Length
Write-Host ("APK kesz: {0} ({1:N0} B)" -f $assetName, $size) -ForegroundColor Green
Write-Host "SHA256: $sha" -ForegroundColor Green

git add $gradlePath
git diff --cached --quiet
if ($LASTEXITCODE -ne 0) {
    git commit -m "Release v$Version"
    if ($LASTEXITCODE -ne 0) {
        Write-Host "HIBA: git commit sikertelen!" -ForegroundColor Red
        exit 1
    }
} else {
    Write-Host "Nincs valtozas, commit kihagyva." -ForegroundColor Yellow
}

git tag "v$Version"
git push
if ($LASTEXITCODE -ne 0) {
    Write-Host "HIBA: git push sikertelen!" -ForegroundColor Red
    exit 1
}
git push origin "v$Version"
if ($LASTEXITCODE -ne 0) {
    Write-Host "HIBA: tag push sikertelen!" -ForegroundColor Red
    exit 1
}

$notes = "MVP Launcher Mobile v$Version`n`n" +
    "- Android launcher (me.gabix.mvplauncher), Rust mag + vekony Kotlin hej`n" +
    "- 1.19.4 / 1.20 / 1.20.1 Fabric, Pojav runtime`n" +
    "- FIÓKOK kezelés, Microsoft-bejelentkezés, érintéses vezérlő + Quick settings`n`n" +
    "Telepítés: adb install -r MVPLauncherMobile-v$Version.apk`n`n" +
    "SHA256: $sha"

Write-Host "Feltoltes GitHub-ra a gh CLI-val..." -ForegroundColor Yellow
gh release create "v$Version" $assetPath --repo $Repo --title "MVP Launcher Mobile v$Version" --notes $notes
if ($LASTEXITCODE -ne 0) {
    Write-Host "HIBA: GitHub Release feltoltes sikertelen!" -ForegroundColor Red
    exit 1
}

Write-Host ""
Write-Host "KESZ! v$Version publikalva!" -ForegroundColor Green
Write-Host "https://github.com/$Repo/releases/tag/v$Version" -ForegroundColor Cyan
Write-Host ""
