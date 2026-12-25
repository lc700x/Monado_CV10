param(
    [Parameter(Mandatory)][string]$OutputDir,
    [switch]$UnifiedPreview,
    [ValidateSet('arm64-v8a','armeabi-v7a')][string]$PreviewAbi,
    [switch]$NoEmbeddedModels,
    [switch]$NoOfficialHandSdk,
    # Override the SNPE SDK. It must match the DSP skeleton on the target device.
    [string]$SnpeSdk
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$version = '0.1.4-rc.23'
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

# The official Huawei optical hand tracker needs the OEM HiAI runtime, the OEM
# hand module and the SNPE model. Without them the runtime reports the
# controller as 3DoF, so the release build ships them inside the APK and the
# runtime unpacks them on first use. The assets live outside the repository;
# point the build at a directory holding "cv10-kit-sdk/<asset>" files and at an
# SNPE SDK root with include/SNPE and lib/aarch64-android.
$handSdkArguments = @()
if (!$NoOfficialHandSdk) {
    $repo = Split-Path (Split-Path $root -Parent) -Parent
    $research = Join-Path $repo '.research'
    $kitSdkAssets = Join-Path $research 'kit-sdk-assets'
    # 2.17 matches the HTP skeleton on the X4000. With 2.26 the SNPE DSP runtime is
    # unavailable there, the LED detector never loads and controller tracking drops.
    $snpe217 = 'C:/Qualcomm/AIStack/SNPE/2.17.0.231124'
    $snpeSdk = if ($SnpeSdk) { $SnpeSdk } elseif (Test-Path -LiteralPath $snpe217) { $snpe217 } else {
        Write-Warning 'SNPE 2.17 not found; using 2.26, which fails on the X4000.'
        Join-Path $research 'qairt_native/qairt/2.26.2.240911'
    }
    if (!(Test-Path -LiteralPath (Join-Path $kitSdkAssets 'cv10-kit-sdk') -PathType Container)) {
        throw "Official hand SDK assets missing: $kitSdkAssets"
    }
    if (!(Test-Path -LiteralPath (Join-Path $snpeSdk 'include/SNPE') -PathType Container)) {
        throw "SNPE SDK missing: $snpeSdk"
    }
    $handSdkArguments = @(
        "-Pcv10KitSdkAssets=$kitSdkAssets",
        "-Pcv10SnpeSdk=$snpeSdk"
    )
}

$builds = if ($UnifiedPreview) {
    $arguments = @('-Pcv10LauncherPreview=true') + $modelArguments + $handSdkArguments
    if ($PreviewAbi) { $arguments += "-Pcv10Abi=$PreviewAbi" }
    $suffix = if ($PreviewAbi) { "-$PreviewAbi" } else { "-universal" }
    @{ Name = "Monado-CV10-$version$suffix.apk"; Arguments = $arguments }
} else {
    foreach ($abi in 'arm64-v8a', 'armeabi-v7a') {
        # The official HiAI hand tracker is arm64-only, so only that APK carries it.
        $abiHandSdk = if ($abi -eq 'arm64-v8a') { $handSdkArguments } else { @() }
        @{ Name = "Monado-CV10-$version-$abi.apk"; Arguments = @("-Pcv10Abi=$abi") + $modelArguments + $abiHandSdk }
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
