# Install an already verified, extracted release. Compatible with Windows PowerShell 5.1.
[CmdletBinding()]
param(
    [string]$HomeDirectory = $(if ($env:SYNCR_HOME) { $env:SYNCR_HOME } else { Join-Path $env:LOCALAPPDATA 'syncr' }),
    [switch]$AddToPath,
    [string]$Rollback
)
$ErrorActionPreference = 'Stop'
$sourceDirectory = $PSScriptRoot
$installHome = [IO.Path]::GetFullPath($HomeDirectory)
$sourcePrefix = $sourceDirectory.TrimEnd('\', '/') + [IO.Path]::DirectorySeparatorChar
if (($installHome + [IO.Path]::DirectorySeparatorChar).StartsWith($sourcePrefix, [StringComparison]::OrdinalIgnoreCase)) {
    throw 'Installation directory must be outside the extracted release.'
}
[IO.Directory]::CreateDirectory($installHome) | Out-Null
$lock = Join-Path $installHome '.install-lock'
try { New-Item -ItemType Directory -Path $lock -ErrorAction Stop | Out-Null }
catch { throw "Another installation is active (lock: $lock)." }
$stage = $null
function Write-Atomic([string]$Path, [string]$Value) {
    $temporary = "$Path.new"
    [IO.File]::WriteAllText($temporary, $Value, [Text.Encoding]::ASCII)
    # PS 5.1 converts ordinary $null to an empty string for this .NET string
    # argument; NullString preserves the null meaning "no backup filename".
    if ([IO.File]::Exists($Path)) { [IO.File]::Replace($temporary, $Path, [NullString]::Value) }
    else { [IO.File]::Move($temporary, $Path) }
}
function Test-DaemonRunning([string]$LauncherPath) {
    # Windows PowerShell 5.1 maps native stderr to ErrorRecords, even for an
    # expected "no daemon" exit. Limit Continue to this read-only probe.
    $ErrorActionPreference = 'Continue'
    & $LauncherPath status --all *> $null
    # Old versions only have the global status command.
    if ($LASTEXITCODE -eq 2) { & $LauncherPath status *> $null }
    return ($LASTEXITCODE -eq 0)
}
try {
    $serviceConfig = Join-Path $installHome 'service\config-directory'
    $launcher = Join-Path $installHome 'bin\syncr.cmd'
    if (Test-Path -LiteralPath $launcher) {
        $running = Test-DaemonRunning $launcher
        if (-not $running -and (Test-Path -LiteralPath $serviceConfig)) {
            $previous = $env:SYNCR_CONFIG
            $registered = ([IO.File]::ReadAllText($serviceConfig)).TrimEnd([char]13, [char]10)
            if ($registered -ne $previous) {
                try {
                    $env:SYNCR_CONFIG = $registered
                    $running = Test-DaemonRunning $launcher
                } finally { $env:SYNCR_CONFIG = $previous }
            }
        }
        if ($running) { throw 'Daemon is running; stop it with service.ps1 stop (or syncr daemon stop), then retry.' }
    }
    $version = if ($Rollback) { $Rollback } else { (Get-Content -LiteralPath (Join-Path $sourceDirectory 'VERSION') -Raw).Trim() }
    if ($version -notmatch '^[A-Za-z0-9_+\-][A-Za-z0-9._+\-]*$') { throw 'Invalid release version.' }
    $destination = Join-Path $installHome "versions\$version"
    [IO.Directory]::CreateDirectory((Join-Path $installHome 'versions')) | Out-Null
    [IO.Directory]::CreateDirectory((Join-Path $installHome 'bin')) | Out-Null
    if ($Rollback) {
        if (-not (Test-Path -LiteralPath $destination -PathType Container)) { throw "Version $version is not installed." }
    } else {
        if (Test-Path -LiteralPath $destination) { throw "Version $version already exists; release versions are immutable (use -Rollback $version to select it)." }
        foreach ($required in @('bin\syncr.bat', 'runtime\bin\java.exe')) {
            if (-not (Test-Path -LiteralPath (Join-Path $sourceDirectory $required))) { throw "Release lacks $required." }
        }
        $stage = Join-Path $installHome ('versions\.staging-' + [Guid]::NewGuid().ToString('N'))
        [IO.Directory]::CreateDirectory($stage) | Out-Null
        Get-ChildItem -LiteralPath $sourceDirectory -Force | Copy-Item -Destination $stage -Recurse -Force
        & (Join-Path $stage 'bin\syncr.bat') --version
        if ($LASTEXITCODE -ne 0) { throw 'Bundled runtime validation failed; current installation was not changed.' }
        Move-Item -LiteralPath $stage -Destination $destination
        $stage = $null
    }
    & (Join-Path $destination 'bin\syncr.bat') --version
    if ($LASTEXITCODE -ne 0) { throw 'Selected version failed validation.' }
    $shim = @'
@echo off
setlocal DisableDelayedExpansion
set /p "SYNCR_RELEASE="<"%~dp0..\current-version"
"%~dp0..\versions\%SYNCR_RELEASE%\bin\syncr.bat" %*
'@
    Write-Atomic $launcher ($shim.Replace("`n", "`r`n") + "`r`n")
    foreach ($helper in @('service.ps1', 'service.sh')) {
        $helperSource = Join-Path $destination $helper
        if (Test-Path -LiteralPath $helperSource) { Copy-Item -LiteralPath $helperSource -Destination (Join-Path $installHome $helper) -Force }
    }
    $current = Join-Path $installHome 'current-version'
    if (Test-Path -LiteralPath $current) {
        Write-Atomic (Join-Path $installHome 'previous-version') ([IO.File]::ReadAllText($current))
    }
    Write-Atomic $current ($version + "`n")
    Write-Output "Installed syncr $version at $installHome"
    # The shortcut follows current-version through the stable launcher.
    $programs = [Environment]::GetFolderPath('Programs')
    if ($installHome -eq (Join-Path $env:LOCALAPPDATA 'syncr') -and $programs) {
        $shortcut = Join-Path $programs 'Syncr.lnk'
        if (-not (Test-Path -LiteralPath $shortcut)) {
            $link = (New-Object -ComObject WScript.Shell).CreateShortcut($shortcut)
            $link.TargetPath = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
            $link.Arguments = '-WindowStyle Hidden -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "' + (Join-Path $installHome 'service.ps1') + '" tray'
            $link.WorkingDirectory = $installHome
            $link.Description = 'Open Syncr in the notification area'
            $link.Save()
        }
    }
    if ($AddToPath) {
        $bin = Join-Path $installHome 'bin'
        if ($bin.Contains(';')) { throw 'A PATH directory cannot contain semicolons.' }
        $old = [Environment]::GetEnvironmentVariable('Path', 'User')
        $entries = @($old -split ';' | ForEach-Object { [Environment]::ExpandEnvironmentVariables($_.Trim().Trim('"')).TrimEnd('\') })
        if ($entries -notcontains $bin.TrimEnd('\')) {
            $new = if ([string]::IsNullOrEmpty($old)) { $bin } else { $old.TrimEnd(';') + ';' + $bin }
            [Environment]::SetEnvironmentVariable('Path', $new, 'User')
        }
        Write-Output "Open a new terminal to run syncr. Use syncr tray to show the icon."
    } else {
    Write-Output "Add $installHome\bin to PATH. Run $installHome\service.ps1 install to enable login startup."
    }
    Write-Output 'Configuration, registered folders, and their .syncr state were not moved or deleted.'
} finally {
    if ($stage -and (Test-Path -LiteralPath $stage)) { Remove-Item -LiteralPath $stage -Recurse -Force }
    Remove-Item -LiteralPath $lock -Force
}
