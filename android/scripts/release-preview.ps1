# release-preview.ps1 - one-command Pellin Android preview build.
#
# What this does, start to finish:
#   1. Fresh-clones the source repo into a scratch folder on D:.
#   2. Copies in the build inputs a fresh clone cannot carry (they are
#      gitignored): the sherpa-onnx AAR, the bundled VAD model, and the
#      bundled speech-model assets, all taken from the source checkout.
#   3. Runs the repo's build-preview.ps1 there (tests, lint, signed
#      release APKs, signature + zipalign + asset checks).
#   4. Lists android\dist in the scratch clone, with sizes and hashes.
#
# It encodes the manual 2.3.2 / 2.3.4 release procedure, including its
# two failure lessons: native commands (git) write progress to stderr,
# so $ErrorActionPreference stays 'Continue' with explicit exit checks;
# and a clone without the gitignored inputs fails the VAD/asset gates.
#
# Usage:
#   .\release-preview.ps1 [-Ref android-v2.3.4] [-Scratch D:\scratch-flow-release]
#
# -Ref defaults to the source repo's current HEAD. The source repo is
# never modified. The scratch folder is deleted and recreated each run.

param(
    [string]$SourceRepo = 'C:\Users\joeln\code\flow-linux',
    [string]$Scratch = 'D:\scratch-flow-release',
    [string]$SdkRoot = 'C:\Users\joeln\code\flow-linux\.scratch-1.3\sdk',
    [string]$Ref = ''
)

$ErrorActionPreference = 'Continue'
$fail = $null

function Fail([string]$message) {
    Write-Host "FAILED: $message" -ForegroundColor Red
    exit 1
}

if (!(Test-Path -LiteralPath $SourceRepo)) { Fail "Source repo not found: $SourceRepo" }
if (!$env:JAVA_HOME) {
    $adoptium = 'C:\Program Files\Eclipse Adoptium\jdk-17.0.20.101-hotspot'
    if (Test-Path -LiteralPath $adoptium) { $env:JAVA_HOME = $adoptium }
}

# --- Fresh clone -------------------------------------------------------------
if (Test-Path -LiteralPath $Scratch) {
    Remove-Item -LiteralPath $Scratch -Recurse -Force
    if (Test-Path -LiteralPath $Scratch) { Fail "Could not clear scratch folder: $Scratch" }
}
git clone $SourceRepo $Scratch
if ($LASTEXITCODE -ne 0) { Fail "git clone failed ($LASTEXITCODE)" }
if ($Ref) {
    git -C $Scratch checkout $Ref
    if ($LASTEXITCODE -ne 0) { Fail "git checkout $Ref failed ($LASTEXITCODE)" }
}
$head = git -C $Scratch rev-parse HEAD
Write-Host "Building from $head"

# --- Sync the gitignored build inputs ---------------------------------------
$srcAndroid = Join-Path $SourceRepo 'android'
$dstAndroid = Join-Path $Scratch 'android'

$aars = Get-ChildItem -LiteralPath (Join-Path $srcAndroid 'app\libs') -Filter '*.aar' -ErrorAction SilentlyContinue
if (!$aars) { Fail "No sherpa-onnx AAR under $srcAndroid\app\libs - the source checkout cannot build." }
$dstLibs = Join-Path $dstAndroid 'app\libs'
New-Item -ItemType Directory -Force -Path $dstLibs | Out-Null
foreach ($aar in $aars) { Copy-Item -LiteralPath $aar.FullName -Destination $dstLibs }

$srcAssets = Join-Path $srcAndroid 'app\src\main\assets'
$dstAssets = Join-Path $dstAndroid 'app\src\main\assets'
$vad = Join-Path $srcAssets 'silero_vad.onnx'
if (!(Test-Path -LiteralPath $vad)) { Fail "Bundled VAD model missing from source checkout: $vad" }
Copy-Item -LiteralPath $vad -Destination $dstAssets
$srcModels = Join-Path $srcAssets 'models'
if (Test-Path -LiteralPath $srcModels) {
    Copy-Item -LiteralPath $srcModels -Destination $dstAssets -Recurse
}
Write-Host "Build inputs synced from the source checkout."

# --- Build -------------------------------------------------------------------
$buildScript = Join-Path $dstAndroid 'scripts\build-preview.ps1'
if (!(Test-Path -LiteralPath $buildScript)) { Fail "build-preview.ps1 not found in the clone: $buildScript" }
& powershell -NoProfile -ExecutionPolicy Bypass -File $buildScript -SdkRoot $SdkRoot
$buildExit = $LASTEXITCODE
if ($buildExit -ne 0) { Fail "build-preview.ps1 exited $buildExit" }

# --- Report ------------------------------------------------------------------
$dist = Join-Path $dstAndroid 'dist'
Write-Host ""
Write-Host "Preview build complete. Release files in $dist :"
Get-ChildItem -LiteralPath $dist | Sort-Object Name | ForEach-Object {
    Write-Host ("  {0}  {1:N0} bytes" -f $_.Name, $_.Length)
}
Get-ChildItem -LiteralPath $dist -Filter '*.apk' | ForEach-Object {
    $hash = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLower()
    Write-Host ("  sha256 {0}  {1}" -f $hash, $_.Name)
}
exit 0
