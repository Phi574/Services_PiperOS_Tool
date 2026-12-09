param(
    [Parameter(Mandatory = $true)]
    [string]$ApkPath,
    [string]$OutputPath
)

$ErrorActionPreference = 'Stop'
$productName = 'Services'
$localRoot = Join-Path $env:USERPROFILE ".android\PiperOS\$productName"
$propertiesFile = Join-Path $localRoot 'signing.properties'
$signing = @{}
if (-not (Test-Path -LiteralPath $propertiesFile -PathType Leaf)) {
    throw "Private signing properties missing at $propertiesFile. Keep this file outside the repository."
}
foreach ($line in Get-Content -LiteralPath $propertiesFile) {
    if ($line -match '^\s*([^#=]+)=(.*)$') { $signing[$Matches[1].Trim()] = $Matches[2].Trim() }
}
$required = @('storeFile','storePassword','keyAlias','keyPassword','v31StoreFile','v31StorePassword','v31KeyAlias','v31KeyPassword','v32ClassicalStoreFile','v32ClassicalStorePassword','v32ClassicalKeyAlias','v32ClassicalKeyPassword','v32PqcStoreFile','v32PqcStorePassword','v32PqcKeyAlias','v32PqcKeyPassword')
foreach ($name in $required) {
    if ([string]::IsNullOrWhiteSpace($signing[$name])) { throw "Missing '$name' in local signing properties." }
}
$v31Lineage = Join-Path $localRoot 'Services-lineage-v31.bin'
$v32ClassicalLineage = Join-Path $localRoot 'Services-lineage-v32-classical.bin'
$v32PqcLineage = Join-Path $localRoot 'Services-lineage-v32-pqc.bin'
foreach ($lineage in @($v31Lineage,$v32ClassicalLineage,$v32PqcLineage)) {
    if (-not (Test-Path -LiteralPath $lineage -PathType Leaf)) { throw "Public signing lineage missing: $lineage" }
}
$inputApk = (Resolve-Path -LiteralPath $ApkPath).Path
if ([string]::IsNullOrWhiteSpace($OutputPath)) {
    $OutputPath = Join-Path (Split-Path -Parent $inputApk) (([IO.Path]::GetFileNameWithoutExtension($inputApk)) + '-signed.apk')
}
$outputDirectory = Split-Path -Parent $OutputPath
New-Item -ItemType Directory -Force -Path $outputDirectory | Out-Null
$OutputPath = [IO.Path]::GetFullPath($OutputPath)
$sdkCandidates = @($env:ANDROID_SDK_ROOT,$env:ANDROID_HOME,(Join-Path $env:LOCALAPPDATA 'Android\Sdk')) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) }
$sdkRoot = $sdkCandidates | Where-Object { Test-Path (Join-Path $_ 'build-tools') } | Select-Object -First 1
if (-not $sdkRoot) { throw 'Android SDK build-tools were not found.' }
$buildTools = Get-ChildItem (Join-Path $sdkRoot 'build-tools') -Directory | Where-Object { $_.Name -match '^\d+(\.\d+)+$' } | Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
$apksigner = Join-Path $buildTools.FullName 'apksigner.bat'
if (-not (Test-Path -LiteralPath $apksigner)) { throw "apksigner missing: $apksigner" }
if (-not (Get-Command java.exe -ErrorAction SilentlyContinue)) {
    $javaHome = @($env:JAVA_HOME,$env:ANDROID_STUDIO_JDK,(Join-Path $env:ProgramFiles 'Android\Android Studio\jbr')) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) -and (Test-Path (Join-Path $_ 'bin\java.exe')) } | Select-Object -First 1
    if (-not $javaHome) { throw 'Set JAVA_HOME to an installed JDK before signing.' }
    $env:JAVA_HOME = $javaHome
    $env:PATH = "$(Join-Path $javaHome 'bin');$env:PATH"
}
$env:PIPEROS_ROOT_PASS = $signing.storePassword
$env:PIPEROS_V31_PASS = $signing.v31StorePassword
$env:PIPEROS_V32_CLASSICAL_PASS = $signing.v32ClassicalStorePassword
$env:PIPEROS_V32_PQC_PASS = $signing.v32PqcStorePassword
$env:PIPEROS_ROOT_KEY_PASS = $signing.keyPassword
$env:PIPEROS_V31_KEY_PASS = $signing.v31KeyPassword
$env:PIPEROS_V32_CLASSICAL_KEY_PASS = $signing.v32ClassicalKeyPassword
$env:PIPEROS_V32_PQC_KEY_PASS = $signing.v32PqcKeyPassword
try {
    $signArgs = @(
        'sign',
        '--v1-signing-enabled','true','--v2-signing-enabled','true','--v3-signing-enabled','true','--v4-signing-enabled','true',
        '--rotation-min-sdk-version','33','--hybrid-min-sdk-version','37',
        '--lineage',$v31Lineage,'--ks',$signing.storeFile,'--ks-key-alias',$signing.keyAlias,'--ks-pass','env:PIPEROS_ROOT_PASS','--key-pass','env:PIPEROS_ROOT_KEY_PASS',
        '--next-signer','--ks',$signing.v31StoreFile,'--ks-key-alias',$signing.v31KeyAlias,'--ks-pass','env:PIPEROS_V31_PASS','--key-pass','env:PIPEROS_V31_KEY_PASS',
        '--next-signer','--signer-for-min-sdk-version','37','--signer-lineage',$v32ClassicalLineage,'--hybrid-signer-role','classical','--ks',$signing.v32ClassicalStoreFile,'--ks-key-alias',$signing.v32ClassicalKeyAlias,'--ks-pass','env:PIPEROS_V32_CLASSICAL_PASS','--key-pass','env:PIPEROS_V32_CLASSICAL_KEY_PASS',
        '--next-signer','--signer-for-min-sdk-version','37','--signer-lineage',$v32PqcLineage,'--hybrid-signer-role','pqc','--ks',$signing.v32PqcStoreFile,'--ks-key-alias',$signing.v32PqcKeyAlias,'--ks-pass','env:PIPEROS_V32_PQC_PASS','--key-pass','env:PIPEROS_V32_PQC_KEY_PASS',
        '--out',$OutputPath,$inputApk
    )
    & $apksigner @signArgs
    if ($LASTEXITCODE -ne 0) { throw "apksigner failed with exit code $LASTEXITCODE" }
} finally {
    'PIPEROS_ROOT_PASS','PIPEROS_V31_PASS','PIPEROS_V32_CLASSICAL_PASS','PIPEROS_V32_PQC_PASS','PIPEROS_ROOT_KEY_PASS','PIPEROS_V31_KEY_PASS','PIPEROS_V32_CLASSICAL_KEY_PASS','PIPEROS_V32_PQC_KEY_PASS' | ForEach-Object { Remove-Item "Env:$_" -ErrorAction SilentlyContinue }
}
if (-not (Test-Path -LiteralPath "$OutputPath.idsig" -PathType Leaf)) { throw "V4 sidecar was not created: $OutputPath.idsig" }
& $apksigner verify --verbose --print-certs --v4-signature-file "$OutputPath.idsig" $OutputPath
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
$v2Check = & $apksigner verify --verbose --min-sdk-version 24 --max-sdk-version 27 $OutputPath 2>&1 | Out-String
if ($LASTEXITCODE -ne 0 -or $v2Check -notmatch 'Verified using v2 scheme \(APK Signature Scheme v2\): true') {
    throw 'V2 compatibility signature verification failed.'
}
Write-Output "Signed $productName APK with v1/v2/v3/v3.1/v3.2 and verified its v4 .idsig sidecar."
Write-Output "APK: $OutputPath"
Write-Output "V4:  $OutputPath.idsig"
