#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Kit,
    [Parameter(Mandatory)][string]$Profile,
    [Parameter(Mandatory)][string]$Results,
    [string]$Baseline = 'evidence/01/profiles/0.1.0.json',
    [string]$JavaHome
)
$ErrorActionPreference = 'Stop'
$kitRoot = (Resolve-Path -LiteralPath $Kit).Path
$current = (Resolve-Path -LiteralPath $Profile).Path
$original = (Resolve-Path -LiteralPath $Baseline).Path
$work = [IO.Path]::GetFullPath($Results,(Get-Location).Path)
$bin = Split-Path -Parent (& "$kitRoot/scripts/Prepare-Engine.ps1" -JavaHome $JavaHome -PassThru).Java
$classes = New-Item -ItemType Directory -Path "$work/prep"
$lib = "$kitRoot/tools/lib/*"
& "$bin/javac" -encoding UTF-8 -cp $lib -d $classes.FullName "$PSScriptRoot/PowerControl.java" "$PSScriptRoot/SupportControl.java"
if ($LASTEXITCODE) { throw '编译夹具失败' }
$opts = @("-Djava.io.tmpdir=$work", '-cp', ($lib + [IO.Path]::PathSeparator + $classes.FullName))
& "$bin/java" @opts PowerControl $current "$work/inputs/power"
if ($LASTEXITCODE) { throw '生成强度试验失败' }
foreach ($action in 'idle','remove') {
    & "$bin/java" @opts SupportControl $original $current "$work/inputs/$action" $action
    if ($LASTEXITCODE) { throw '生成支撑试验失败' }
}
foreach ($name in 'power','idle','remove') {
    & "$kitRoot/scripts/Start-Engine.ps1" -JavaHome $JavaHome -Offline -Results "$work/runs" -Mode execute -Id $name -InputPath "$work/inputs/$name"
}
