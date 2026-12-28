# Optional login task for the current Windows user. Does not store account or repository passwords.
[CmdletBinding()]
param(
    [Parameter(Position=0)]
    [ValidateSet('tray','login-status','login-off','login-background','login-desktop','install','render','start','stop','status','uninstall','run')]
    [string]$Action = 'status',
    [switch]$WithTray,
    [string]$ConfigDirectory = $(if ($env:SYNCR_CONFIG) { $env:SYNCR_CONFIG } elseif ($env:XDG_CONFIG_HOME) { Join-Path $env:XDG_CONFIG_HOME 'syncr' } else { Join-Path $env:APPDATA 'syncr' })
)
$ErrorActionPreference = 'Stop'
$base = $PSScriptRoot
$serviceDirectory = Join-Path $base 'service'
$configFile = Join-Path $serviceDirectory 'config-directory'
$launcher = Join-Path $base 'bin\syncr.cmd'
$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$taskName = 'syncr-' + $identity.User.Value
$taskFile = Join-Path $serviceDirectory 'syncr-task.xml'
function Load-Config {
    if (-not (Test-Path -LiteralPath $configFile)) { throw 'Run service.ps1 install (or render) first.' }
    $env:SYNCR_CONFIG = ([IO.File]::ReadAllText($configFile)).TrimEnd("`r", "`n")
}
function Test-DaemonRunning {
    $ErrorActionPreference = 'Continue'
    & $launcher status --all *> $null
    return ($LASTEXITCODE -eq 0)
}
function Stop-Daemon {
    Load-Config
    if (Test-DaemonRunning) {
        & $launcher daemon stop
        if ($LASTEXITCODE -ne 0) { throw 'Daemon stop failed.' }
        for ($attempt = 0; $attempt -lt 30; $attempt++) {
            if (-not (Test-DaemonRunning) -and -not (Test-Path -LiteralPath (Join-Path $env:SYNCR_CONFIG 'daemon.pid'))) { return }
            Start-Sleep -Seconds 1
        }
        throw 'Daemon did not stop within 30 seconds.'
    }
}
function Render-Task {
    if (-not (Test-Path -LiteralPath $launcher)) { throw 'Run the installer first; this helper belongs in the installation directory.' }
    $config = [IO.Path]::GetFullPath($ConfigDirectory)
    if ($config -match '[\r\n]') { throw 'Configuration path must not contain line breaks.' }
    [IO.Directory]::CreateDirectory($serviceDirectory) | Out-Null
    [IO.File]::WriteAllText($configFile, $config + "`n", (New-Object Text.UTF8Encoding($false)))
    $powershell = [Security.SecurityElement]::Escape((Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'))
    $command = '-WindowStyle Hidden -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "' + (Join-Path $base 'service.ps1') + '" run'
    if ($Action -eq 'login-desktop' -or ($WithTray -and $Action -in @('render', 'install'))) {
        $command += ' -WithTray'
    }
    $arguments = [Security.SecurityElement]::Escape($command)
    $sid = $identity.User.Value
    $xml = @"
<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo><Description>Syncr encrypted folder synchronization for the current user</Description></RegistrationInfo>
  <Triggers><LogonTrigger><Enabled>true</Enabled><UserId>$sid</UserId></LogonTrigger></Triggers>
  <Principals><Principal id="SyncrUser"><UserId>$sid</UserId><LogonType>InteractiveToken</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>
  <Settings><MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy><DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries><StopIfGoingOnBatteries>false</StopIfGoingOnBatteries><StartWhenAvailable>true</StartWhenAvailable><ExecutionTimeLimit>PT0S</ExecutionTimeLimit><RestartOnFailure><Interval>PT1M</Interval><Count>3</Count></RestartOnFailure></Settings>
  <Actions Context="SyncrUser"><Exec><Command>$powershell</Command><Arguments>$arguments</Arguments></Exec></Actions>
</Task>
"@
    [IO.File]::WriteAllText($taskFile, $xml, [Text.Encoding]::Unicode)
    Write-Output $taskFile
}
function Start-Tray([bool]$Attach) {
    $version = [IO.File]::ReadAllText((Join-Path $base 'current-version')).Trim()
    if ($version -notmatch '^[A-Za-z0-9][A-Za-z0-9._+-]*$') { throw 'Invalid release version' }
    $app = Join-Path $base "versions\$version"
    $arguments = '-cp "' + $app + '\lib\*" io.fginc.syncr.cli.DesktopTray'
    if ($Attach) { $arguments += ' --attach' }
    Start-Process -FilePath (Join-Path $app 'runtime\bin\javaw.exe') -ArgumentList $arguments
}
if ($Action.StartsWith('login-')) {
    $task = Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
    if ($Action -eq 'login-off') {
        if ($task) { Unregister-ScheduledTask -TaskName $taskName -Confirm:$false }
    } elseif ($Action -ne 'login-status') {
        Render-Task | Out-Null
        $xml = [IO.File]::ReadAllText($taskFile)
        Register-ScheduledTask -TaskName $taskName -Xml $xml -Force | Out-Null
    }
    $task = Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
    if (-not $task -or $task.State -eq 'Disabled') { Write-Output 'off' }
    elseif ($task.Actions.Arguments -match ' -WithTray$') { Write-Output 'desktop' }
    else { Write-Output 'background' }
    exit 0
}
switch ($Action) {
    'tray' {
        if (-not $env:SYNCR_CONFIG -and (Test-Path -LiteralPath $configFile)) { Load-Config }
        Start-Tray $false
    }
    'render' { Render-Task }
    'install' {
        Render-Task
        Register-ScheduledTask -TaskName $taskName -Xml ([IO.File]::ReadAllText($taskFile)) -Force | Out-Null
        Write-Output 'Enabled startup at user login. Run service.ps1 start to start now.'
        Write-Output 'Roots without registered passphrase files are skipped; register file paths with syncr daemon add.'
    }
    'run' {
        Load-Config
        if ($WithTray) { Start-Tray $true }
        $logs = Join-Path $base 'logs'
        [IO.Directory]::CreateDirectory($logs) | Out-Null
        $ErrorActionPreference = 'Continue'
        & $launcher daemon run --no-prompt >> (Join-Path $logs 'daemon.log') 2>&1
        exit $LASTEXITCODE
    }
    'start' { Load-Config; Start-ScheduledTask -TaskName $taskName }
    'stop' {
        Stop-Daemon
        # The task's foreground process exits after the daemon flushes and closes its state.
    }
    'status' { Get-ScheduledTask -TaskName $taskName; Get-ScheduledTaskInfo -TaskName $taskName }
    'uninstall' {
        Stop-Daemon
        Unregister-ScheduledTask -TaskName $taskName -Confirm:$false
        Write-Output 'Removed login task. Installed versions, configuration, and managed folders are retained.'
    }
}
