# Check the actual installed XML with the Windows Task Scheduler, without
# registering, replacing or starting any task on this computer.
param([Parameter(Mandatory=$true)][string]$TaskFile)
$ErrorActionPreference = 'Stop'
$scheduler = New-Object -ComObject 'Schedule.Service'
$scheduler.Connect()
$xml = [IO.File]::ReadAllText($TaskFile)
$validateOnly = 1 # TASK_VALIDATE_ONLY, mutually exclusive with CREATE and UPDATE
$scheduler.GetFolder('\').RegisterTask(
    ('syncr-validation-' + [guid]::NewGuid()), $xml, $validateOnly, $null, $null, 0
) | Out-Null
Write-Output 'PASS Windows Task Scheduler validated XML without registration'
