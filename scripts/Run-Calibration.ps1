#requires -Version 7.2
<#
Run each orientation, position, installation path and probe setting in a new GameTest world.
For a locally installed engine, pass its scripts/Start-Engine.ps1 with -EngineScript.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Results,
    [string]$EngineScript = "$PSScriptRoot/Run-World.ps1",
    [string]$JavaHome,
    [switch]$Offline
)
$ErrorActionPreference = 'Stop'
$folder = [IO.Path]::GetFullPath($Results, (Get-Location).Path)
$engine = (Resolve-Path -LiteralPath $EngineScript).Path
$settings = @{ Results = $folder; Offline = $Offline }
if ($JavaHome) { $settings.JavaHome = $JavaHome }
& $engine @settings -Mode calibration-profile -Id profile
$poses = Get-Content -LiteralPath "$folder/profile/poses.json" -Raw -Encoding utf8 | ConvertFrom-Json
foreach ($pose in $poses) {
    foreach ($mode in 'reference-on', 'runner-on', 'reference-off', 'runner-off') {
        & $engine @settings -Mode $mode -Id "$($pose.id)-$mode" -InputPath "$folder/profile/$($pose.id)"
    }
}
& python -B "$PSScriptRoot/verify_calibration.py" $folder --write
if ($LASTEXITCODE) { throw "校准比对未通过，请查阅 $folder/comparison.json 和各轮原始记录" }
