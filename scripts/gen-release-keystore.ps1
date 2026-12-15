<#
.SYNOPSIS
Generates a PKCS12 release keystore for signing p2pecho Android APKs outside Git.

.PARAMETER OutPath
Destination keystore file path (default: D:\tunnel\secrets\p2pecho-release.jks).

.PARAMETER Alias
Key alias inside the keystore (default: p2pecho).

.PARAMETER DName
Distinguished Name (X.500) for the signing certificate.

.PARAMETER ValidityDays
Certificate validity period in days (default: 10000).

.PARAMETER Force
Overwrite an existing keystore file at OutPath if present.
#>
[CmdletBinding()]
param(
    [string]$OutPath = "D:\tunnel\secrets\p2pecho-release.jks",
    [string]$Alias = "p2pecho",
    [string]$DName = "CN=p2pecho, O=Incognitums, L=Bangkok, C=TH",
    [int]$ValidityDays = 10000,
    [switch]$Force
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if ((Test-Path -LiteralPath $OutPath) -and (-not $Force)) {
    throw "Keystore already exists at '$OutPath'. Pass -Force to overwrite."
}

$keytoolCandidates = @()
if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
    $keytoolCandidates += (Join-Path $env:JAVA_HOME "bin\keytool.exe")
}
$keytoolCandidates += "C:\Users\csuti\.p2pbeam\jdk-17\bin\keytool.exe"

$keytoolPath = $null
foreach ($candidate in $keytoolCandidates) {
    if (Test-Path -LiteralPath $candidate) {
        $keytoolPath = $candidate
        break
    }
}
if (-not $keytoolPath) {
    $cmd = Get-Command "keytool.exe" -ErrorAction SilentlyContinue
    if ($cmd) {
        $keytoolPath = $cmd.Source
    }
}
if (-not $keytoolPath) {
    throw "Could not find keytool.exe. Set JAVA_HOME or install JDK 17."
}

function ConvertFrom-SecureToPlain([Security.SecureString]$Secure) {
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($Secure)
    try {
        return [Runtime.InteropServices.Marshal]::PtrToStringAuto($bstr)
    } finally {
        [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    }
}

$storePassPlain = $env:P2PECHO_KEYSTORE_PASSWORD
if ([string]::IsNullOrWhiteSpace($storePassPlain)) {
    $secStore = Read-Host "Enter new keystore password (min 6 chars)" -AsSecureString
    $secStoreConfirm = Read-Host "Confirm keystore password" -AsSecureString
    $storePassPlain = ConvertFrom-SecureToPlain $secStore
    $storePassConfirm = ConvertFrom-SecureToPlain $secStoreConfirm
    if ($storePassPlain -ne $storePassConfirm) {
        throw "Keystore passwords do not match."
    }
}
if ($storePassPlain.Length -lt 6) {
    throw "Keystore password must be at least 6 characters."
}

$keyPassPlain = $env:P2PECHO_KEY_PASSWORD
if ([string]::IsNullOrWhiteSpace($keyPassPlain)) {
    $secKey = Read-Host "Enter key password (leave empty to reuse keystore password)" -AsSecureString
    $keyPassPlain = ConvertFrom-SecureToPlain $secKey
    if ([string]::IsNullOrEmpty($keyPassPlain)) {
        $keyPassPlain = $storePassPlain
    }
}
if ($keyPassPlain.Length -lt 6) {
    throw "Key password must be at least 6 characters."
}

$parentDir = Split-Path -Parent $OutPath
if (-not [string]::IsNullOrWhiteSpace($parentDir)) {
    New-Item -ItemType Directory -Force -Path $parentDir | Out-Null
}
if (Test-Path -LiteralPath $OutPath) {
    Remove-Item -LiteralPath $OutPath -Force
}

& $keytoolPath -genkeypair `
    -keystore $OutPath `
    -storetype PKCS12 `
    -alias $Alias `
    -keyalg RSA `
    -keysize 4096 `
    -validity $ValidityDays `
    -dname $DName `
    -storepass $storePassPlain `
    -keypass $keyPassPlain

if ($LASTEXITCODE -ne 0) {
    throw "keytool -genkeypair failed with exit code $LASTEXITCODE"
}

Write-Host ""
Write-Host "=== Certificate Fingerprint (SHA-256) ===" -ForegroundColor Green
& $keytoolPath -list -v `
    -keystore $OutPath `
    -storetype PKCS12 `
    -alias $Alias `
    -storepass $storePassPlain | Select-String -Pattern "Alias name:|Creation date:|Owner:|Issuer:|Valid from:|SHA256:"

Write-Host ""
Write-Host "Keystore saved to: $OutPath" -ForegroundColor Cyan
Write-Host "To encode Base64 for GitHub Secret ANDROID_KEYSTORE_BASE64 (copies to clipboard without printing):"
Write-Host "  [Convert]::ToBase64String([IO.File]::ReadAllBytes('$OutPath')) | Set-Clipboard"
