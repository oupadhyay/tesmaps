<#
Keeps the current debug APK outside the build folder and sends it to the Mac with Taildrop.
On the Mac the files arrive in ~/Downloads; install them with install-apk.sh.

  ./gradlew.bat :app:assembleDebug
  tools/send-apk.ps1 -Label wss-switch              # add -WithScript to send install-apk.sh too
  tools/send-apk.ps1 -File C:\dev\tesmaps-builds\<file>.apk     # send a kept build again
#>
param(
    [string]$Label,
    [string]$File,
    [switch]$WithScript,
    [string]$To = 'ojasws-macbook-pro',
    [string]$Builds = 'C:\dev\tesmaps-builds'
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path $PSScriptRoot
if (-not $File) {
    if ($Label -notmatch '^[a-z0-9-]+$') { throw 'Give -Label (a-z, 0-9, -) or -File' }
    if (git -C $repo status --porcelain) { throw 'Commit first, so that the file name identifies the source' }
    $commit = git -C $repo rev-parse --short HEAD
    $File = Join-Path $Builds "tesmaps-$Label-$commit.apk"
    if (Test-Path $File) { throw "$File exists already" }
    New-Item -ItemType Directory -Force $Builds | Out-Null
    Copy-Item (Join-Path $repo 'android/app/build/outputs/apk/debug/app-debug.apk') $File
    $hash = (Get-FileHash $File -Algorithm SHA256).Hash.ToLower()
    [IO.File]::AppendAllText((Join-Path $Builds 'SHA256SUMS'), "$hash *$(Split-Path $File -Leaf)`n")
}
$send = @($File)
if ($WithScript) { $send += Join-Path $PSScriptRoot 'install-apk.sh' }
tailscale file cp @send "${To}:"
if ($LASTEXITCODE) { throw "Taildrop failed. Is $To awake and on Tailscale?" }
"Sent $(($send | Split-Path -Leaf) -join ', ') to $To"
