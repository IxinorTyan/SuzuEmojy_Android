param(
    [Parameter(Mandatory = $true)][string]$SourceApk,
    [Parameter(Mandatory = $true)][string]$OutputApk,
    [Parameter(Mandatory = $true)][string]$BuildTools,
    [string]$Python = 'python',
    [string]$ModuleDirectory,
    [string]$KeyStore = (Join-Path $env:USERPROFILE '.android/debug.keystore'),
    [string]$KeyAlias = 'androiddebugkey',
    [string]$StorePassword = 'pass:android',
    [string]$KeyPassword = 'pass:android'
)

$ErrorActionPreference = 'Stop'
$source = (Resolve-Path -LiteralPath $SourceApk).Path
$output = [IO.Path]::GetFullPath($OutputApk)
if ($source -eq $output) { throw 'Source and optimized output must differ.' }
$apksigner = Join-Path $BuildTools 'apksigner.bat'
$zipalign = Join-Path $BuildTools 'zipalign.exe'
$optimizer = Join-Path $PSScriptRoot 'optimize_apk.py'

function Get-SignerDigest([string]$Apk) {
    $certificate = & $apksigner verify --print-certs $Apk
    if ($LASTEXITCODE -ne 0) { throw "Invalid APK signature: $Apk" }
    $match = $certificate | Select-String '^Signer #1 certificate SHA-256 digest: (.+)$'
    return $match.Matches[0].Groups[1].Value
}

$sourceSigner = Get-SignerDigest $source
$projectRoot = Split-Path -Parent $PSScriptRoot
$workRoot = Join-Path $projectRoot 'build/apk-optimizer'
New-Item -ItemType Directory -Path $workRoot -Force | Out-Null
$run = Join-Path $workRoot ([guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $run | Out-Null
$unsigned = Join-Path $run 'compressed.apk'
$aligned = Join-Path $run 'aligned.apk'
$signed = Join-Path $run 'signed.apk'
$arguments = @($optimizer, $source, $unsigned, '--cache', (Join-Path $projectRoot 'build/apk-deflate-cache'))
if ($ModuleDirectory) { $arguments += @('--module-dir', $ModuleDirectory) }
& $Python @arguments
if ($LASTEXITCODE -ne 0) { throw 'Lossless APK compression failed.' }
& $zipalign -p -f 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw 'APK alignment failed.' }
& $apksigner sign --ks $KeyStore --ks-key-alias $KeyAlias --ks-pass $StorePassword --key-pass $KeyPassword --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true --v4-signing-enabled false --out $signed $aligned
if ($LASTEXITCODE -ne 0) { throw 'APK signing failed.' }
$signedSigner = Get-SignerDigest $signed
if ($signedSigner -cne $sourceSigner) { throw 'Signer changed; output was not published.' }
& $zipalign -c -p 4 $signed
if ($LASTEXITCODE -ne 0) { throw 'Signed APK alignment check failed.' }
& $Python $optimizer $source $signed --verify-only
if ($LASTEXITCODE -ne 0) { throw 'APK payload changed; output was not published.' }
if ((Get-Item -LiteralPath $signed).Length -ge (Get-Item -LiteralPath $source).Length) {
    throw 'Optimized signed APK is not smaller; output was not published.'
}
Copy-Item -LiteralPath $signed -Destination $output
Write-Host ('Optimized APK: {0:N0} -> {1:N0} bytes' -f (Get-Item -LiteralPath $source).Length, (Get-Item -LiteralPath $output).Length)
