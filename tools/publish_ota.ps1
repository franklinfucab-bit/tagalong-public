# Copy the latest debug APK into the OTA folder and write version.json for the in-app updater.
# Serve the folder on the LAN, e.g.:  python -m http.server 8000 --directory <OtaDir>
param([string]$OtaDir = (Join-Path $PSScriptRoot '..\..\ota'))
$ErrorActionPreference = 'Stop'
$apkDir = Join-Path $PSScriptRoot '..\app\build\outputs\apk\debug'
$meta = Get-Content (Join-Path $apkDir 'output-metadata.json') -Raw | ConvertFrom-Json
$element = $meta.elements[0]
New-Item -ItemType Directory -Force $OtaDir | Out-Null
$apkName = 'tagalong-latest.apk'
Copy-Item (Join-Path $apkDir $element.outputFile) (Join-Path $OtaDir "$apkName.tmp") -Force
Move-Item (Join-Path $OtaDir "$apkName.tmp") (Join-Path $OtaDir $apkName) -Force
$version = [ordered]@{ versionCode = $element.versionCode; versionName = $element.versionName; apk = $apkName;
    sha256 = (Get-FileHash (Join-Path $OtaDir $apkName) -Algorithm SHA256).Hash.ToLower() }
[IO.File]::WriteAllText((Join-Path (Resolve-Path $OtaDir) 'version.json'), ($version | ConvertTo-Json))
Write-Host "Published $($element.versionName) ($($element.versionCode)) to $OtaDir"
