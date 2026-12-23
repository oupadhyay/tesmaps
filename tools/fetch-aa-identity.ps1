<#
.SYNOPSIS
Installs the head unit certificate that Android Auto requires.

.DESCRIPTION
Android Auto accepts only client certificates issued by "Google Automotive Link". The open-source aasdk project
publishes one that was issued to a JVC Kenwood head unit. This script downloads that pair from a fixed commit and
stores the key as PKCS#8. It belongs to a third party: keep it out of git and use it only with your own phone.

.EXAMPLE
pwsh tools/fetch-aa-identity.ps1 -Install [-Serial <adb serial>]
#>
#Requires -Version 7
param(
    [string]$OutDir = (Join-Path $HOME '.tesmaps/headunit'),
    # Also copies the pair into the debug app on the connected phone.
    [switch]$Install,
    [string]$Serial,
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
)

$ErrorActionPreference = 'Stop'
$source = 'https://raw.githubusercontent.com/opencardev/aasdk/9bf6adf933665dee26532201719fac14a047ccf1/cert'

$certPem = Invoke-RestMethod "$source/headunit.crt"
$keyPem = Invoke-RestMethod "$source/headunit.key"

# The published file splits its Base64 padding over two lines, which CreateFromPem refuses.
$der = [Convert]::FromBase64String(($certPem -replace '-----[A-Z ]+-----' -replace '\s'))
$cert = [Security.Cryptography.X509Certificates.X509Certificate2]::new($der)
$rsa = [Security.Cryptography.RSA]::Create()
$rsa.ImportFromPem($keyPem)
$certKey = [Security.Cryptography.X509Certificates.RSACertificateExtensions]::GetRSAPublicKey($cert)
if ($certKey.ExportSubjectPublicKeyInfoPem() -ne $rsa.ExportSubjectPublicKeyInfoPem()) {
    throw 'The downloaded key does not belong to the certificate.'
}

$OutDir = (New-Item -ItemType Directory -Force $OutDir).FullName
[IO.File]::WriteAllText((Join-Path $OutDir 'headunit.crt'), $cert.ExportCertificatePem())
[IO.File]::WriteAllText((Join-Path $OutDir 'headunit.key'), $rsa.ExportPkcs8PrivateKeyPem())
"Installed in $OutDir. Issuer: $($cert.Issuer). Valid until $($cert.NotAfter.ToString('yyyy-MM-dd'))."

if ($Install) {
    $device = if ($Serial) { @('-s', $Serial) } else { @() }
    foreach ($file in 'headunit.crt', 'headunit.key') {
        Get-Content -Raw (Join-Path $OutDir $file) |
            & $Adb @device shell "run-as com.tesmaps.app sh -c 'umask 077; mkdir -p files/headunit && cat > files/headunit/$file'"
        if ($LASTEXITCODE -ne 0) { throw "Could not install $file. Is the debug app installed?" }
    }
    'Installed in the app.'
}
