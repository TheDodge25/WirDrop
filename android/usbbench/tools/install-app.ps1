<#
.SYNOPSIS
  Installs the newest p8p-usbbench-<version>.apk from usbbench\ on the phone (or the one given),
  after checking its SHA-256 if you pass one, and starts the app.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\install-app.ps1
  powershell -ExecutionPolicy Bypass -File .\install-app.ps1 -Apk .\usbbench\p8p-usbbench-0.6.1.apk -Sha256 22050303...
#>
param(
    [string]$Root = (Split-Path -Parent $MyInvocation.MyCommand.Path),
    [string]$Apk,
    [string]$Sha256
)
$ErrorActionPreference = "Stop"
$adb = Join-Path $Root "platform-tools\adb.exe"
if (-not (Test-Path $adb)) { throw "No ${adb}: run setup-laptop.ps1 first." }

if (-not $Apk) {
    $Apk = Get-ChildItem (Join-Path $Root "usbbench") -Filter "p8p-usbbench-*.apk" |
        Where-Object { $_.BaseName -match '^p8p-usbbench-\d+(\.\d+)+$' } |
        Sort-Object { [version]($_.BaseName -replace '^p8p-usbbench-', '') } -Descending |
        Select-Object -First 1 -ExpandProperty FullName
}
if (-not $Apk) { throw "No p8p-usbbench-<version>.apk in $Root\usbbench." }

$hash = (Get-FileHash -Algorithm SHA256 $Apk).Hash.ToLower()
Write-Host "APK:     $Apk"
Write-Host "SHA-256: $hash"
if ($Sha256 -and $hash -ne $Sha256.ToLower()) { throw "SHA-256 differs from the expected ${Sha256}: not installing." }

$out = (& $adb install -r $Apk 2>&1 | Out-String)
Write-Host $out
if ($out -match "INSTALL_FAILED_UPDATE_INCOMPATIBLE") {
    Write-Warning ("The app on the phone was signed with another key. Removing it (adb uninstall dev.p8p.usbbench) " +
        "also deletes its logs and received files on the phone: run pull-logs.ps1 first.")
    exit 1
}
if ($out -notmatch "Success") { exit 1 }

$ver = (& $adb shell dumpsys package dev.p8p.usbbench | Select-String "versionName" | Select-Object -First 1).Line.Trim()
Write-Host "Installed: $ver"
& $adb shell am force-stop dev.p8p.usbbench
& $adb shell am start -n dev.p8p.usbbench/.MainActivity | Out-Null
Write-Host "Started. On the phone: tap Receive AirDrop and keep that screen open. On the iPhone or iPad:"
Write-Host "AirDrop set to Everyone for 10 Minutes, then Share > AirDrop > the phone. Then run pull-logs.ps1."
