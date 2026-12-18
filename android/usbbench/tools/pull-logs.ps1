<#
.SYNOPSIS
  Copies the test app's logs and received files from the phone to dongle-route\logs\ and prints
  the key lines of the newest AirDrop log.

.DESCRIPTION
  Logs are copied again every time (the newest may still be growing); received files only once.
  Each copy is named <Prefix>-<name on the phone>.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\pull-logs.ps1 -Prefix laptop
#>
param(
    [string]$Root = (Split-Path -Parent $MyInvocation.MyCommand.Path),
    [string]$Prefix = "laptop"
)
$ErrorActionPreference = "Stop"
$adb = Join-Path $Root "platform-tools\adb.exe"
if (-not (Test-Path $adb)) { throw "No ${adb}: run setup-laptop.ps1 first." }
$remote = "/sdcard/Android/data/dev.p8p.usbbench/files"
$logs = Join-Path $Root "dongle-route\logs"
New-Item -ItemType Directory -Force -Path $logs | Out-Null

$names = @(& $adb shell ls $remote 2>$null | ForEach-Object { $_.Trim() } |
    Where-Object { $_ -match '^(airdrop|hopbench)-.*\.txt$' })
foreach ($n in $names) {
    & $adb pull "$remote/$n" (Join-Path $logs "$Prefix-$n") | Out-Null
}
Write-Host "$($names.Count) log(s) copied to $logs"

$got = @(& $adb shell ls "$remote/AirDrop" 2>$null | ForEach-Object { $_.Trim() } | Where-Object { $_ })
foreach ($n in $got) {
    $dst = Join-Path $logs "$Prefix-received-$n"
    if (-not (Test-Path -LiteralPath $dst)) {
        & $adb pull "$remote/AirDrop/$n" $dst | Out-Null
        Write-Host "received file: $n"
    }
}

$latest = Get-ChildItem $logs -Filter "$Prefix-airdrop-*.txt" | Sort-Object Name -Descending | Select-Object -First 1
if ($latest) {
    Write-Host ""
    Write-Host "Key lines of $($latest.Name):"
    Select-String -LiteralPath $latest.FullName -Pattern @(
        'our channel', 'moved from channel', 'IQK', 'request \d', 'received \d', 'upload', 'following',
        'data peer on our channel', 'bulk to us', 'connection ended', 'error', 'WARN', 'exited', 'exit \d'
    ) | ForEach-Object { $_.Line }
}
