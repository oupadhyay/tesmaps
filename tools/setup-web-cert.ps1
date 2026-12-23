<#
Gets or renews the HTTPS certificate for the phone-hosted web page and installs it in the debug app.

  $env:DUCKDNS_TOKEN = '<token>'
  .\tools\setup-web-cert.ps1 -Name <duckdns-name> -Lego <path to lego.exe> [-Serial <adb serial>] [-Staging]

Needs lego v5 (https://github.com/go-acme/lego/releases), OpenSSL (bundled with Git for Windows) and adb.
Run it again before the certificate expires. Restart the smoke server in the app afterwards.
The host name is public: it appears in Certificate Transparency logs.
#>
param(
    [Parameter(Mandatory)][ValidatePattern('^[a-z0-9-]+$')][string]$Name,
    [Parameter(Mandatory)][string]$Lego,
    [string]$Serial,
    [string]$Address = '169.254.77.1',
    [string]$OpenSsl = "$env:ProgramFiles\Git\usr\bin\openssl.exe",
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$DataDir = "$env:LOCALAPPDATA\tesmaps\acme",
    [switch]$Staging,
    [switch]$SkipInstall
)
$ErrorActionPreference = 'Stop'
if (-not $env:DUCKDNS_TOKEN) { throw 'Set DUCKDNS_TOKEN first.' }
$domain = "$Name.duckdns.org"

$query = "domains=$Name&token=$([uri]::EscapeDataString($env:DUCKDNS_TOKEN))&ip=$Address"
$reply = try { Invoke-RestMethod "https://www.duckdns.org/update?$query" } catch { throw 'DuckDNS update request failed.' }
if ("$reply".Trim() -ne 'OK') { throw 'DuckDNS refused the update. Check the name and token.' }
Write-Host "$domain -> $Address"

$server = if ($Staging) { 'letsencrypt-staging' } else { 'letsencrypt' }
$store = Join-Path $DataDir $server
# DuckDNS can take more than lego's default of one minute to publish a record.
$env:DUCKDNS_PROPAGATION_TIMEOUT = '240'
& $Lego run --accept-tos --account-id tesmaps --server $server --path $store --key-type EC256 --dns duckdns --dns.resolvers 8.8.8.8:53 --dns.resolvers 9.9.9.9:53 --domains $domain
if ($LASTEXITCODE -ne 0) { throw 'Certificate request failed.' }

$chain = Get-ChildItem $store -Recurse -Filter "$domain.crt" | Select-Object -First 1
$key = Get-ChildItem $store -Recurse -Filter "$domain.key" | Select-Object -First 1
if (-not $chain -or -not $key) { throw "Certificate files not found under $store" }
$chainPem = Get-Content $chain.FullName -Raw
$keyPem = (& $OpenSsl pkcs8 -topk8 -nocrypt -in $key.FullName) -join "`n"
if ($LASTEXITCODE -ne 0 -or $keyPem -notmatch 'BEGIN PRIVATE KEY') { throw 'Could not convert the key to PKCS#8.' }
& $OpenSsl x509 -in $chain.FullName -noout -subject -issuer -enddate
if ($SkipInstall) { return }

$device = if ($Serial) { @('-s', $Serial) } else { @() }
foreach ($file in @{ 'fullchain.pem' = $chainPem; 'privkey.pem' = $keyPem }.GetEnumerator()) {
    $target = "files/tls/$($file.Key)"
    $file.Value | & $Adb @device shell "run-as com.tesmaps.app sh -c 'umask 077; mkdir -p files/tls && cat > $target'"
    if ($LASTEXITCODE -ne 0) { throw "Could not install $($file.Key). Is the debug app installed?" }
}
Write-Host "Installed. Restart the smoke server, then open https://${domain}:8443/"
