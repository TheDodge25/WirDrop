<#
.SYNOPSIS
  Gets a Windows PC ready to test the P8P AirDrop test app on the phone: a working folder,
  Google's Android platform-tools (adb), and a check that the phone answers.

.DESCRIPTION
  Nothing is built here: the app arrives as a ready APK. The Wi-Fi adapter plugs into the phone,
  not into this PC. This PC only installs the APK on the phone and copies the logs back.

  Creates (under -Root):
    platform-tools\         adb.exe, downloaded from dl.google.com
    usbbench\               put p8p-usbbench-*.apk here
    dongle-route\logs\      logs and received files copied from the phone
  and copies install-app.ps1 and pull-logs.ps1 there.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\setup-laptop.ps1 -Root C:\mosey-p8p
#>
param([string]$Root = "C:\mosey-p8p")
$ErrorActionPreference = "Stop"

foreach ($d in @($Root, "$Root\usbbench", "$Root\dongle-route\logs")) {
    New-Item -ItemType Directory -Force -Path $d | Out-Null
}

$adb = Join-Path $Root "platform-tools\adb.exe"
if (Test-Path $adb) {
    Write-Host "platform-tools already in $Root\platform-tools"
} else {
    $zip = Join-Path $env:TEMP "platform-tools-latest-windows.zip"
    Write-Host "Downloading Android platform-tools from Google (about 7 MB)..."
    Invoke-WebRequest -UseBasicParsing -Uri "https://dl.google.com/android/repository/platform-tools-latest-windows.zip" -OutFile $zip
    Expand-Archive -Path $zip -DestinationPath $Root -Force
    Remove-Item $zip
}
& $adb version

# The other scripts go beside the folders they use.
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
if ((Resolve-Path $here).Path -ne (Resolve-Path $Root).Path) {
    foreach ($s in @("install-app.ps1", "pull-logs.ps1", "README.md")) {
        $src = Join-Path $here $s
        if (Test-Path $src) { Copy-Item $src -Destination $Root -Force }
    }
}

Write-Host ""
Write-Host "Phone: connect it by USB cable with USB debugging on (Settings > System > Developer options),"
Write-Host "or pair it over Wi-Fi: Developer options > Wireless debugging > Pair device with pairing code, then"
Write-Host "  $adb pair <ip:port> <code>    and    $adb connect <ip:port shown on the Wireless debugging screen>"
Write-Host "Accept the 'Allow debugging?' prompt on the phone the first time."
Write-Host ""
& $adb devices -l
Write-Host "Next: put the APK in $Root\usbbench and run install-app.ps1 there."
