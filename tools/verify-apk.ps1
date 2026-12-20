param([string]$ApkPath = (Join-Path $PSScriptRoot '../app/build/outputs/apk/debug/app-debug.apk'))
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $ApkPath).Path)
try {
    foreach ($required in @('android/runtime.js', 'android/background-start.js', 'android/mobile.css', 'android/mobile.js', 'adapter/patches.json')) {
        if (!$archive.GetEntry("assets/$required")) { throw "APK is missing runtime asset: $required" }
    }
    foreach ($entry in $archive.Entries) {
        if ($entry.FullName -match '^assets/extension/|^assets/(?:app|modules|background|core)/|^lib/|^assets/omni\.ja$') {
            throw "Unexpected bundled extension code or engine: $($entry.FullName)"
        }
    }
    if (!($archive.Entries | Where-Object { $_.FullName -match '^res/drawable-nodpi(?:-v\d+)?/extension_icon\.png$' })) {
        throw 'APK is missing the extension launcher icon'
    }
    Write-Output 'APK verified: Android host and runtime only; extension business code is downloaded on device.'
} finally { $archive.Dispose() }
