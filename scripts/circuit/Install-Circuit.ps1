#requires -Version 7.2
<#
Install the opt-in circuit worker into a private Windows virtual environment.
Supply -WheelDirectory for an offline install. No global packages, profile
changes, PATH edits or game files are needed.
#>
[CmdletBinding()]
param(
    [string]$CircuitHome = $env:RSL_CIRCUIT_HOME,
    [string]$Python,
    [string]$WheelDirectory
)
$ErrorActionPreference = 'Stop'
if (!$CircuitHome -and $env:RSL_HOME) { $CircuitHome = Join-Path $env:RSL_HOME 'circuit' }
if (!$CircuitHome -or ![IO.Path]::IsPathFullyQualified($CircuitHome)) {
    throw '请用 -CircuitHome 指定本机工具的绝对目录，或配置 RSL_CIRCUIT_HOME。'
}
if (!$IsWindows) { throw '此安装脚本支持 Windows x64。' }
if (!$Python) { $Python = (Get-Command python.exe -CommandType Application | Select-Object -First 1).Source }
& $Python -I -B -c 'import platform, sys; sys.exit(0 if sys.implementation.name=="cpython" and sys.version_info[:2]==(3,12) and platform.machine()=="AMD64" else 1)'
if ($LASTEXITCODE) { throw '请用 -Python 指定 Windows x64 CPython 3.12 的 python.exe。' }

$source = @()
if ($WheelDirectory) {
    $source = @('--no-index', '--find-links', (Resolve-Path -LiteralPath $WheelDirectory).Path)
}
$environment = Join-Path $CircuitHome 'venv'
$executable = Join-Path $environment 'Scripts/python.exe'
$previousTemp = $env:TEMP
$previousTmp = $env:TMP
try {
    $env:TEMP = $env:TMP = [IO.Directory]::CreateDirectory($CircuitHome).FullName
    & $Python -I -B -m venv $environment
    if ($LASTEXITCODE) { throw "无法建立隔离环境 $environment" }
    & $executable -I -B -m pip --isolated install --no-input --disable-pip-version-check --no-cache-dir `
        --only-binary=:all: @source 'nucleation==0.22.0'
    if ($LASTEXITCODE) { throw 'Nucleation 0.22.0 安装失败。离线安装请用 -WheelDirectory 指定本地 wheel 目录。' }
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'worker.py') -Destination (Join-Path $CircuitHome 'worker.py')
    & (Join-Path $PSScriptRoot 'Test-Circuit.ps1') -CircuitHome $CircuitHome
} finally {
    $env:TEMP = $previousTemp
    $env:TMP = $previousTmp
}
Write-Output "RSL_CIRCUIT_HOME  $CircuitHome"
