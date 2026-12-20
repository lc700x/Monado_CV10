param(
    [Parameter(Mandatory)][string]$OutputDir,
    [switch]$UnifiedPreview,
    [ValidateSet('arm64-v8a','armeabi-v7a')][string]$PreviewAbi,
    [switch]$NoEmbeddedModels
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$version = '0.1.4-rc.19'
if ($PreviewAbi -and !$UnifiedPreview) { throw 'PreviewAbi requires UnifiedPreview' }

# The interaction render models ship inside the runtime so that 3D Home can draw
# the CF20 grip and the 6DoF kit grips without any user supplied file. Without
# them the runtime enumerates no render model for those hands.
$modelArguments = @()
if (!$NoEmbeddedModels) {
    $cf20Model = Join-Path $root 'assets/models/cf20/cv20_cf20.glb'
    $kitModelDir = Join-Path $root 'assets/models/kit'
    if (!(Test-Path -LiteralPath $cf20Model -PathType Leaf)) { throw "CF20 render model missing: $cf20Model" }
    foreach ($hand in 'left', 'right') {
        $kitModel = Join-Path $kitModelDir "cv10_kit_$hand.glb"
        if (!(Test-Path -LiteralPath $kitModel -PathType Leaf)) { throw "6DoF kit render model missing: $kitModel" }
    }
    $modelArguments = @(
        "-Pcv10ControllerModel=$cf20Model",
        "-Pcv10KitControllerModelDir=$kitModelDir"
    )
}

$builds = if ($UnifiedPreview) {
    $arguments = @('-Pcv10LauncherPreview=true') + $modelArguments
    if ($PreviewAbi) { $arguments += "-Pcv10Abi=$PreviewAbi" }
    $suffix = if ($PreviewAbi) { "-$PreviewAbi" } else { "-universal" }
    @{ Name = "Monado-CV10-$version$suffix.apk"; Arguments = $arguments }
} else {
    foreach ($abi in 'arm64-v8a', 'armeabi-v7a') {
        @{ Name = "Monado-CV10-$version-$abi.apk"; Arguments = @("-Pcv10Abi=$abi") + $modelArguments }
    }
}
$bt = Join-Path $env:ANDROID_HOME 'build-tools/36.0.0'
$key = $env:CV10_ANDROID_KEYSTORE
$passwordArgs = @()
if (!$key) {
    $key = Join-Path $env:USERPROFILE '.android/debug.keystore'
    $passwordArgs = @('--ks-pass', 'pass:android')
}
if (!(Test-Path -LiteralPath $key -PathType Leaf)) { throw "Signing keystore not found: $key" }
$key = (Get-Item -LiteralPath $key).FullName
$dest = (New-Item -ItemType Directory -Force $OutputDir).FullName
Push-Location $root
try {
    foreach ($build in $builds) {
        $name = $build.Name
        $buildLog = "$dest/$name-build.log"
        $gradleArguments = $build.Arguments
        # Gradle writes javac deprecation notes to stderr; PowerShell turns
        # those into error records, so keep the exit code as the only verdict.
        $previousPreference = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        & .\gradlew.bat --console=plain --max-workers=6 @gradleArguments :src:xrt:targets:openxr_android:packageOutOfProcessRelease 2>&1 | Out-File -FilePath $buildLog -Encoding utf8
        $gradleExit = $LASTEXITCODE
        $ErrorActionPreference = $previousPreference
        if ($gradleExit) { throw "Build failed. See $buildLog" }
        $inputApk = Get-Item src/xrt/targets/openxr_android/build/outputs/apk/outOfProcess/release/openxr_android-outOfProcess-release-unsigned.apk
        if (!$inputApk) { throw "Unsigned APK missing" }
        & "$bt/zipalign.exe" -f -P 16 4 $inputApk.FullName "$dest/aligned.tmp.apk"
        if ($LASTEXITCODE) { throw 'zipalign failed' }
        & "$bt/apksigner.bat" sign --ks $key --ks-key-alias androiddebugkey @passwordArgs --v4-signing-enabled false --out "$dest/$name" "$dest/aligned.tmp.apk"
        if ($LASTEXITCODE) { throw 'Signing failed' }
        & "$bt/apksigner.bat" verify --verbose --print-certs "$dest/$name" > "$dest/$name-signature.txt"
        if ($LASTEXITCODE) { throw 'Signature verification failed' }
        & "$bt/zipalign.exe" -c -P 16 4 "$dest/$name"
        if ($LASTEXITCODE) { throw 'Alignment verification failed' }
    }
    $checksums = foreach ($build in $builds) {
        $name = $build.Name
        (Get-FileHash "$dest/$name" -Algorithm SHA256).Hash.ToLowerInvariant() + "  " + $name
    }
    $checksums | Set-Content "$dest/SHA256SUMS.txt" -Encoding ascii
} finally { Pop-Location }
