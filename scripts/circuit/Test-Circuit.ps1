#requires -Version 7.2
<#
Check the installed binding and exercise a physical driver in a fresh world.
#>
[CmdletBinding()]
param([string]$CircuitHome = $env:RSL_CIRCUIT_HOME)
$ErrorActionPreference = 'Stop'
if (!$CircuitHome -and $env:RSL_HOME) { $CircuitHome = Join-Path $env:RSL_HOME 'circuit' }
if (!$CircuitHome -or ![IO.Path]::IsPathFullyQualified($CircuitHome)) {
    throw '请指定 -CircuitHome 绝对目录，或配置 RSL_CIRCUIT_HOME。'
}
$python = Join-Path $CircuitHome 'venv/Scripts/python.exe'
$worker = Join-Path $CircuitHome 'worker.py'
if (!(Test-Path -LiteralPath $python -PathType Leaf) -or !(Test-Path -LiteralPath $worker -PathType Leaf)) {
    throw '预检组件未安装，请运行 Install-Circuit.ps1。'
}
$info = & $python -I -B $worker --version | ConvertFrom-Json
if ($LASTEXITCODE -or $info.name -ne 'mc-tick' -or $info.binding -ne '0.22.0' -or $info.adapter -ne 'rsl.mc-tick/2') {
    throw "组件版本不匹配，请重新运行 Install-Circuit.ps1。$($info.message)"
}
$requests = @(
    '{"op":"install","palette":[["minecraft:stone",{}],["minecraft:redstone_wire",{"east":"none","west":"none","north":"none","south":"none","power":"0"}]],"blocks":[[0,64,0,0],[0,65,0,1]],"ports":{"p":{"x":0,"y":65,"z":0}},"drivers":{"p":{"x":-1,"y":65,"z":0}}}'
    '{"op":"read","advance":false}'
    '{"op":"drive","port":"p","requested":15}'
    '{"op":"read","advance":true}'
    '{"op":"drive","port":"p","requested":0}'
    '{"op":"read","advance":false}'
)
$rows = @($requests | & $python -I -B $worker | ForEach-Object { $_ | ConvertFrom-Json })
if ($LASTEXITCODE -or $rows.Count -ne $requests.Count -or $rows[0].tick -ne 0 -or
    $rows[1].values.p -ne 0 -or $rows[2].status -ne 'APPLIED' -or $rows[3].tick -ne 1 -or
    $rows[3].values.p -ne 15 -or $rows[4].status -ne 'APPLIED' -or $rows[5].tick -ne 1 -or
    $rows[5].values.p -ne 0) {
    throw "工作进程安装或驱动读回失败。$($rows[-1].message)"
}
$info
