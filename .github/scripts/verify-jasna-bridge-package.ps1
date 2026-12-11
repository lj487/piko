param(
    [Parameter(Mandatory=$true)][string]$AppDir,
    [Parameter(Mandatory=$true)][string]$ExpectedJarHash,
    [Parameter(Mandatory=$true)][string]$Work
)
$ErrorActionPreference = 'Stop'
$AppDir = (Resolve-Path -LiteralPath $AppDir).Path
$jar = Join-Path $AppDir 'app/desktopApp-desktop.jar'
$exe = Join-Path $AppDir 'Piko.exe'
if (!(Test-Path -LiteralPath $jar -PathType Leaf)) { throw "Missing desktop JAR" }
if ((Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash -ne $ExpectedJarHash) {
    throw 'Packaged desktop JAR differs from verified build'
}
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::OpenRead($jar)
try {
    foreach ($name in @('MainKt','JasnaDownloadBridge','JasnaUploadBridge')) {
        if ($null -eq $zip.GetEntry("dev/piko/desktop/$name.class")) {
            throw "Required class missing: $name"
        }
    }
} finally { $zip.Dispose() }
$cfg = @(Get-ChildItem (Join-Path $AppDir 'app') -Filter '*.cfg')
if ($cfg.Count -ne 1 -or !(Select-String -LiteralPath $cfg[0].FullName -SimpleMatch 'java-options=-Dpiko.jasna.standalone=true' -Quiet)) {
    throw 'Standalone update isolation flag missing'
}
$null = New-Item -ItemType Directory -Force -Path $Work
$Work = (Resolve-Path -LiteralPath $Work).Path
$root = Join-Path $Work 'batches'
$bridge = Join-Path $root '.piko-bridge'
$profileDir = Join-Path $Work 'profile'
$null = New-Item -ItemType Directory -Force -Path $bridge,$profileDir
$null = New-Item -ItemType File -Force -Path (Join-Path $bridge 'enabled')
$oldRoot = $env:PIKO_BATCH_ROOT
$oldJava = $env:JAVA_TOOL_OPTIONS
$process = $null
try {
    $env:PIKO_BATCH_ROOT = $root
    $env:JAVA_TOOL_OPTIONS = '-Dpiko.home="' + $profileDir + '"'
    $process = Start-Process -FilePath $exe -ArgumentList '--disable-gpu' -WorkingDirectory $AppDir -PassThru
    $deadline = (Get-Date).AddSeconds(100)
    $first = $null
    $passed = $false
    while ((Get-Date) -lt $deadline) {
        try {
            $d = Get-Item -LiteralPath (Join-Path $bridge 'ready.json') -ErrorAction Stop
            $u = Get-Item -LiteralPath (Join-Path $bridge 'upload-ready.json') -ErrorAction Stop
            $dj = Get-Content -LiteralPath $d.FullName -Raw | ConvertFrom-Json
            $uj = Get-Content -LiteralPath $u.FullName -Raw | ConvertFrom-Json
            $now = [DateTime]::UtcNow
            if ($dj.version -eq 1 -and $uj.version -eq 1 -and
                $null -ne $uj.scanAgeMs -and $uj.scanAgeMs -le 45000 -and
                ($now - $d.LastWriteTimeUtc).TotalSeconds -lt 12 -and
                ($now - $u.LastWriteTimeUtc).TotalSeconds -lt 12) {
                if ($null -eq $first) {
                    $first = @($d.LastWriteTimeUtc,$u.LastWriteTimeUtc)
                } elseif ($d.LastWriteTimeUtc -gt $first[0] -and $u.LastWriteTimeUtc -gt $first[1]) {
                    $passed = $true
                    break
                }
            }
        } catch { # Heartbeats can be temporarily absent while the application starts.
        }
        Start-Sleep -Seconds 2
    }
    if (!$passed) { throw 'Packaged Piko failed to produce two fresh, advancing bridge heartbeats' }
    Write-Host "Verified actual packaged Piko bridge startup: $AppDir"
} finally {
    if ($process) {
        & taskkill.exe /PID $process.Id /T /F 2>&1 | Out-Host
        # jpackage may have handed off to its same-path child.
        Get-CimInstance Win32_Process -Filter "Name='Piko.exe'" -ErrorAction SilentlyContinue |
            Where-Object { $_.ExecutablePath -eq $exe } |
            ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
    }
    $env:PIKO_BATCH_ROOT = $oldRoot
    $env:JAVA_TOOL_OPTIONS = $oldJava
    if (Test-Path (Join-Path $profileDir 'logs/piko.log')) {
        Get-Content (Join-Path $profileDir 'logs/piko.log') -Tail 60 | Out-Host
    }
}
