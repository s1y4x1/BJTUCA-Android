param(
    [string]$JavaHome,
    [string]$Device,
    [switch]$NoInstall,
    [switch]$NoPublish,
    [switch]$BrowserTest
)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
$OutputEncoding = [Console]::OutputEncoding
$androidRoot = Split-Path $PSScriptRoot -Parent
$previousFixture = $env:ANDROID_EXTENSION_FIXTURE
Push-Location $androidRoot
try {
    if ($JavaHome) { $env:JAVA_HOME = $JavaHome }
    if (!$env:ANDROID_HOME -and !$env:ANDROID_SDK_ROOT -and (Test-Path "$env:LOCALAPPDATA/Android/Sdk")) {
        $env:ANDROID_HOME = "$env:LOCALAPPDATA/Android/Sdk"
    }
    if (!$env:JAVA_HOME) {
        foreach ($candidate in @('D:\Program Files\Android\Android Studio\jbr', 'C:\Program Files\Android\Android Studio\jbr')) {
            if (Test-Path -LiteralPath (Join-Path $candidate 'bin/javac.exe')) { $env:JAVA_HOME = $candidate; break }
        }
    }
    if (!$env:JAVA_HOME) { throw 'Set JAVA_HOME or pass -JavaHome with a JDK 17+ installation.' }
    if (!(Get-Command node -ErrorAction SilentlyContinue)) { throw 'Install Node.js and add it to PATH.' }
    # A clean package prevents stale Gecko native libraries/ZIP holes surviving incremental packaging.
    & .\gradlew.bat :app:clean :app:testDebugUnitTest :app:assembleDebug --console=plain
    if ($LASTEXITCODE -ne 0) { throw 'Android build failed.' }
    $env:ANDROID_EXTENSION_FIXTURE = Join-Path $androidRoot 'app/build/native-adapter/extension'
    # This desktop fixture is for validation only; it is never packaged into the APK.
    & node tools/prepare-extension.mjs
    if ($LASTEXITCODE -ne 0) { throw 'Reference extension adaptation failed.' }
    & node tools/verify-native-adapter.mjs
    if ($LASTEXITCODE -ne 0) { throw 'Native extension adapter verification failed.' }
    & node tools/verify-assets.mjs
    if ($LASTEXITCODE -ne 0) { throw 'Generated asset verification failed.' }
    & $PSScriptRoot/verify-apk.ps1
    if ($BrowserTest) {
        if (!$env:PLAYWRIGHT_MODULE) {
            $bundled = Join-Path $env:USERPROFILE '.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright'
            if (Test-Path -LiteralPath $bundled) { $env:PLAYWRIGHT_MODULE = $bundled }
        }
        & node tools/smoke-webview.mjs
        if ($LASTEXITCODE -ne 0) { throw 'Browser workflow/layout verification failed.' }
    }
    $sdk = $env:ANDROID_HOME
    if (!$sdk) { $sdk = $env:ANDROID_SDK_ROOT }
    if (!$sdk -and (Test-Path local.properties)) {
        $line = Get-Content local.properties | Where-Object { $_ -match '^sdk.dir=' } | Select-Object -First 1
        if ($line) { $sdk = $line.Substring(8).Replace('\:', ':').Replace('\\', '\') }
    }
    $apk = (Resolve-Path app/build/outputs/apk/debug/app-debug.apk).Path
    if ($sdk) {
        $signer = Get-ChildItem (Join-Path $sdk 'build-tools') -Filter apksigner.bat -Recurse | Sort-Object FullName -Descending | Select-Object -First 1
        if ($signer) { & $signer.FullName verify --verbose $apk; if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' } }
        $adb = Join-Path $sdk 'platform-tools/adb.exe'
        if (!$NoInstall -and (Test-Path -LiteralPath $adb)) {
            $connected = @(& $adb devices | Where-Object { $_ -match '^\S+\s+device$' } | ForEach-Object { ($_ -split '\s+')[0] })
            if (!$Device -and $connected.Count -eq 1) { $Device = $connected[0] }
            if (!$Device -and $connected.Count -gt 1) { throw 'Multiple devices connected. Select a serial with -Device.' }
            if ($Device) {
                & $adb -s $Device install -r $apk
                if ($LASTEXITCODE -ne 0) { throw 'Install failed. Check the output; application data was not uninstalled.' }
                & $adb -s $Device shell am force-stop cn.bjtu.courseassistant
                & $adb -s $Device shell am start -n cn.bjtu.courseassistant/.MainActivity
                if ($LASTEXITCODE -ne 0) { throw 'Application launch failed.' }
            } else { Write-Output 'No authorized Android device. The APK is built and verified.' }
        }
    }
    $metadata = Get-Content -LiteralPath 'app/build/outputs/apk/debug/output-metadata.json' -Raw -Encoding UTF8 | ConvertFrom-Json
    $archiveName = "BJTUCA-v$($metadata.elements[0].versionName).apk"
    $archivedApk = (Resolve-Path -LiteralPath (Join-Path '.apk' $archiveName)).Path
    if ((Get-FileHash -LiteralPath $apk).Hash -ne (Get-FileHash -LiteralPath $archivedApk).Hash) { throw 'Archived APK differs from the build output.' }
    $info = Get-Item -LiteralPath $apk
    Write-Output "APK: $apk"
    Write-Output "Archived APK: $archivedApk"
    Write-Output "Size: $([math]::Round($info.Length / 1MB, 2)) MiB"
    Write-Output "SHA256: $((Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash)"
    if (!$NoPublish) {
        if (!$signer) { throw 'Cannot publish without apksigner.' }
        $cert = & $signer.FullName verify --print-certs $apk
        if ($LASTEXITCODE -ne 0 -or !($cert -match 'SHA-256 digest: f7a42662f9b5b8dc887e5b61087e866eeb904c4734474d1d3e792a1c812eccc3$')) { throw 'Unexpected signing certificate; use -NoPublish for local builds.' }
        & node tools/publish.mjs
        if ($LASTEXITCODE -ne 0) { throw 'Release failed.' }
    }
} finally { $env:ANDROID_EXTENSION_FIXTURE = $previousFixture; Pop-Location }
