# Windows PowerShell 5.1. Native tool boundary for build-app.ps1.
function Confirm-SigningIdentity($thumbprint) {
    # Check the same CurrentUser/My store as SignTool before replacing any build output.
    $store = [Security.Cryptography.X509Certificates.X509Store]::new('My', 'CurrentUser')
    try {
        $store.Open([Security.Cryptography.X509Certificates.OpenFlags]::ReadOnly)
        $found = $store.Certificates.Find('FindByThumbprint', $thumbprint, $false)
        if (-not ($found | Where-Object { $_.HasPrivateKey })) {
            throw 'No signing certificate with a private key in CurrentUser/My for SYNCR_WINDOWS_CERT_THUMBPRINT.'
        }
    } finally {
        $store.Close()
    }
}

function Build-Tray($objects, $app, $numbers, $Version) {
    $finder = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
    if (-not (Test-Path -LiteralPath $finder)) { throw 'Install the C++ build tools of Visual Studio 2022.' }
    $studio = & $finder -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath | Select-Object -First 1
    if (-not $studio) { throw 'Install the C++ build tools of Visual Studio 2022.' }

    # A batch file, because the compiler's environment comes from one. /MT keeps the C++ runtime inside the
    # executable: a computer without the Visual C++ redistributable must still be able to open it.
    $script = Join-Path $objects 'compile.cmd'
    @"
@echo off
set "PATH=$(Split-Path -Parent $finder);%PATH%"
call "$studio\VC\Auxiliary\Build\vcvars64.bat" >nul || exit /b 1
echo %WindowsSdkVerBinPath%x64\signtool.exe>"$objects\signtool.txt"
cd /d "$PSScriptRoot" || exit /b 1
rc /nologo /dSYNCR_NUMBERS=$numbers /dSYNCR_VERSION=\"$Version\" /fo "$objects\SyncrTray.res" SyncrTray.rc || exit /b 1
cl /nologo /std:c++20 /utf-8 /permissive- /EHsc /O2 /MT /W4 /WX /guard:cf /Fo"$objects\\" /Fe"$app\SyncrTray.exe" SyncrTray.cpp "$objects\SyncrTray.res" ^
  /link /SUBSYSTEM:WINDOWS /MANIFEST:NO /guard:cf /DYNAMICBASE /NXCOMPAT ws2_32.lib user32.lib shell32.lib gdi32.lib gdiplus.lib advapi32.lib ole32.lib windowsapp.lib || exit /b 1
"@ | Set-Content -LiteralPath $script -Encoding Default
    & $env:ComSpec /d /c "`"$script`""
    if ($LASTEXITCODE -ne 0) { throw 'SyncrTray did not compile.' }
}

function Write-AppArchive($archive, $stage) {
    & (Join-Path $env:SystemRoot 'System32\tar.exe') -a -c -f $archive -C $stage Syncr
    if ($LASTEXITCODE -ne 0) { throw 'The archive was not written.' }
}
