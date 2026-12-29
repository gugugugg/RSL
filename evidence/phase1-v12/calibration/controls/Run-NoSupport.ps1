#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Kit,
    [Parameter(Mandatory)][string]$Profile,
    [Parameter(Mandatory)][string]$Results,
    [string]$JavaHome
)
$ErrorActionPreference = 'Stop'
$kitRoot = (Resolve-Path -LiteralPath $Kit).Path
$current = (Resolve-Path -LiteralPath $Profile).Path
$work = [IO.Path]::GetFullPath($Results,(Get-Location).Path)
$bin = Split-Path -Parent (& "$kitRoot/scripts/Prepare-Engine.ps1" -JavaHome $JavaHome -PassThru).Java
$classes = New-Item -ItemType Directory -Path "$work/prep"
$lib = "$kitRoot/tools/lib/*"
& "$bin/javac" -encoding UTF-8 -cp $lib -d $classes.FullName "$PSScriptRoot/NoSupport.java"
if ($LASTEXITCODE) { throw '编译夹具失败' }
& "$bin/java" "-Djava.io.tmpdir=$work" -cp ($lib + [IO.Path]::PathSeparator + $classes.FullName) NoSupport $current "$work/input"
if ($LASTEXITCODE) { throw '生成无支撑蓝图失败' }
try {
    & "$kitRoot/scripts/Start-Engine.ps1" -JavaHome $JavaHome -Offline -Results "$work/runs" -Mode execute -Id unsupported -InputPath "$work/input"
} catch {
    $instance = Get-ChildItem -Directory -LiteralPath "$work/runs/.engine"
    $failure = Select-String -LiteralPath "$($instance.FullName)/launch.log" -SimpleMatch 'Installation failed: unsupported at '
    if (!$failure -or (Test-Path -LiteralPath "$work/runs/unsupported/observations.json")) { throw }
    Copy-Item -LiteralPath "$($instance.FullName)/gametest.xml" -Destination "$work/runs/unsupported"
    $failure.Line | Set-Content -LiteralPath "$work/runs/unsupported/installation-error.txt" -Encoding utf8
    Write-Host '已确认缺少内部支撑时安装失败，未进入驱动阶段。'
    return
}
throw '缺少内部支撑时没有拒绝安装'
