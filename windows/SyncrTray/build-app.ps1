# Build the Windows app: SyncrTray.exe with the native syncr.exe beside it.
#
#   .\gradlew.bat :syncr-cli:appReleaseArchive     builds both, then runs this
#   .\build-app.ps1 -Cli <syncrn.exe> -Notices <THIRD-PARTY-NOTICES.txt> -Version <version>
#                                                  only the icon, around an existing native image
#
# nativeCompile writes the notices to syncr-cli\build\native, above the directory of the image.
#
# Needs what native-image itself needs on Windows: the C++ build tools of Visual Studio 2022 and a Windows SDK.
# Compatible with Windows PowerShell 5.1.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Cli,
    [Parameter(Mandatory)][string]$Notices,
    [Parameter(Mandatory)][string]$Version,
    [string]$OutDir
)
$ErrorActionPreference = 'Stop'
# Not a default in param(): Windows PowerShell 5.1 has no $PSScriptRoot there yet.
if (-not $OutDir) { $OutDir = Join-Path $PSScriptRoot 'build' }
if ($Version -notmatch '^(\d+)\.(\d+)\.(\d+)[A-Za-z0-9._+-]*$') { throw "Unexpected version: $Version" }
$numbers = '{0},{1},{2},0' -f $Matches[1], $Matches[2], $Matches[3]
if (-not (Test-Path -LiteralPath $Cli -PathType Leaf)) { throw "No native image at $Cli" }
$Cli = (Resolve-Path -LiteralPath $Cli).ProviderPath
if (-not (Test-Path -LiteralPath $Notices -PathType Leaf)) { throw "No third-party notices at $Notices" }
$Notices = (Resolve-Path -LiteralPath $Notices).ProviderPath
$repository = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).ProviderPath

. (Join-Path $PSScriptRoot 'build-tools.ps1')

# Signing is opt-in. A partial configuration must never silently ship unsigned executables.
$thumbprint = $env:SYNCR_WINDOWS_CERT_THUMBPRINT
$timestamp = $env:SYNCR_WINDOWS_TIMESTAMP_URL
$sign = $thumbprint -or $timestamp
if ($sign) {
    if ($thumbprint -notmatch '^[A-Fa-f0-9]{40}$') { throw 'Set SYNCR_WINDOWS_CERT_THUMBPRINT to a 40-digit certificate thumbprint.' }
    if ($timestamp -notmatch '^https?://' -or -not [Uri]::IsWellFormedUriString($timestamp, [UriKind]::Absolute)) {
        throw 'Set SYNCR_WINDOWS_TIMESTAMP_URL to an RFC 3161 timestamp service URL.'
    }
    $timestamp = ([Uri]$timestamp).AbsoluteUri

    Confirm-SigningIdentity $thumbprint
}

function File-Digest($file) {
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        $stream = [IO.File]::OpenRead($file)
        try { return [BitConverter]::ToString($sha.ComputeHash($stream)).Replace('-', '').ToLowerInvariant() }
        finally { $stream.Dispose() }
    } finally { $sha.Dispose() }
}

function Move-Output($source, $target) {
    if ([IO.Directory]::Exists($source)) { [IO.Directory]::Move($source, $target) }
    else { [IO.File]::Move($source, $target) }
}

# Exactly one writer can promote at a time. Every rename stays on this volume.
[IO.Directory]::CreateDirectory($OutDir) | Out-Null
$OutDir = (Resolve-Path -LiteralPath $OutDir).ProviderPath
$name = "syncr-$Version-windows-x86_64-app.zip"
$stage = Join-Path $OutDir ('.stage-' + [Guid]::NewGuid().ToString('N'))
$backup = Join-Path $stage 'previous'
$objects = Join-Path $stage 'obj'
$app = Join-Path $stage 'Syncr'
$archive = Join-Path $stage $name
$keep = $false
$lock = [IO.FileStream]::new((Join-Path $OutDir '.syncr-build.lock'), [IO.FileMode]::CreateNew,
    [IO.FileAccess]::Write, [IO.FileShare]::None, 4096, [IO.FileOptions]::DeleteOnClose)
try {
    [IO.Directory]::CreateDirectory($objects) | Out-Null
    [IO.Directory]::CreateDirectory($app) | Out-Null
    Build-Tray $objects $app $numbers $Version

    # Named syncr inside the app: it is the command, and syncrn only tells it from the JVM launcher on a PATH.
    Copy-Item -LiteralPath $Cli -Destination (Join-Path $app 'syncr.exe')
    foreach ($doc in @('LICENSE', 'NOTICE')) { Copy-Item -LiteralPath (Join-Path $repository $doc) -Destination (Join-Path $app "$doc.txt") }
    Copy-Item -LiteralPath $Notices -Destination (Join-Path $app 'THIRD-PARTY-NOTICES.txt')
    if ($sign) {
        $tool = (Get-Content -LiteralPath (Join-Path $objects 'signtool.txt') -Raw).Trim()
        if (-not (Test-Path -LiteralPath $tool -PathType Leaf)) { throw 'Install Windows SDK Signing Tools.' }
        foreach ($exe in @('syncr.exe', 'SyncrTray.exe')) {
            $file = Join-Path $app $exe
            & $tool sign /sha1 $thumbprint /fd SHA256 /tr $timestamp /td SHA256 $file
            if ($LASTEXITCODE -ne 0) { throw "Signing $exe failed." }
            & $tool verify /pa /all /tw $file
            if ($LASTEXITCODE -ne 0) { throw "Invalid or missing timestamped signature on $exe." }
        }
    } else {
        Write-Output 'Building without Authenticode signatures.'
    }

    $bundled = & (Join-Path $app 'syncr.exe') --version
    if ($LASTEXITCODE -ne 0 -or ($bundled | Select-Object -First 1) -cne "syncr $Version [native]") {
        throw "Expected syncr $Version [native], got $bundled"
    }
    Write-AppArchive $archive $stage
    # Compare every delivered file with the verified tree, including signed executables.
    $check = Join-Path $stage 'check'
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [IO.Compression.ZipFile]::ExtractToDirectory($archive, $check)
    foreach ($file in [IO.Directory]::GetFiles($app)) {
        $copy = Join-Path (Join-Path $check 'Syncr') ([IO.Path]::GetFileName($file))
        if ((File-Digest $file) -ne (File-Digest $copy)) { throw 'Archive content mismatch.' }
    }
    $digest = File-Digest $archive
    [IO.File]::WriteAllText("$archive.sha256", "$digest  $name`n")

    # Record each successful move. A locked ZIP or checksum may fail after the tree moved.
    [IO.Directory]::CreateDirectory($backup) | Out-Null
    $undo = [Collections.Stack]::new()
    try {
        foreach ($leaf in @('Syncr', $name, "$name.sha256")) {
            $destination = Join-Path $OutDir $leaf
            $saved = Join-Path $backup $leaf
            $source = Join-Path $stage $leaf
            if (Test-Path -LiteralPath $destination) {
                Move-Output $destination $saved
                $undo.Push(@($saved, $destination))
            }
            Move-Output $source $destination
            $undo.Push(@($destination, $source))
        }
    } catch {
        $failure = $_
        while ($undo.Count) {
            $pair = $undo.Pop()
            try {
                if (Test-Path -LiteralPath $pair[1]) { throw 'Rollback target occupied.' }
                Move-Output $pair[0] $pair[1]
            } catch {
                $keep = $true
                Write-Warning "Rollback failed. Recover the previous build from $backup. $_"
            }
        }
        throw $failure
    }
    Write-Output "built $(Join-Path $OutDir 'Syncr')"
    Write-Output "wrote $(Join-Path $OutDir $name)"
} finally {
    try {
        if (-not $keep -and (Test-Path -LiteralPath $stage)) {
            Remove-Item -LiteralPath $stage -Recurse -Force
        }
    } finally { $lock.Dispose() }
}
