#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Results,
    [Parameter(Mandatory)][string]$Mode,
    [Parameter(Mandatory)][string]$Id,
    [string]$InputPath='baseline',
    [string]$World,
    [string]$JavaHome,
    [int]$Window=600,
    [switch]$Client,
    [switch]$Offline
)
$ErrorActionPreference='Stop'
if ($Client) { throw '离线引擎用于 GameTest 服务端。图形客户端请使用源码工程的 Run-World.ps1 -Client。' }
$root=Split-Path -Parent $PSScriptRoot
$engine=& "$PSScriptRoot/Prepare-Engine.ps1" -JavaHome $JavaHome -PassThru
$dest=[IO.Path]::GetFullPath($Results,(Get-Location).Path)
$inputRef=if (Test-Path -LiteralPath $InputPath) { (Resolve-Path -LiteralPath $InputPath).Path } else { $InputPath }
. "$PSScriptRoot/World-Trials.ps1"
if (Invoke-RslTrialWorlds -Root $root -Launcher $PSCommandPath -Dest $dest -InputRef $inputRef -Id $Id -Mode $Mode -JavaHome $JavaHome -World $World -Offline:$Offline -Client:$Client -Window $Window) { return }
if ($World) { $World=(Resolve-Path -LiteralPath $World).Path }
elseif ($Mode -in 'execute','batch') {
    $scenario=Join-Path $inputRef 'scenario.json'
    if (Test-Path -LiteralPath $scenario) {
        $origin=(Get-Content -LiteralPath $scenario -Raw | ConvertFrom-Json -AsHashtable).conditions.world
        if ($origin.kind -in 'copy','backup','seed' -or $origin.overlays) { $World=$scenario }
    }
}
if ([IO.Path]::GetFileName($Id) -ne $Id -or $Id -in '.','..') { throw '运行号不能是路径' }
$out=Join-Path $dest $Id
if (Test-Path -LiteralPath "$out/execution.json") { throw "已有此运行号 $out" }
[IO.Directory]::CreateDirectory($out) | Out-Null
$dir=Join-Path $dest ".engine/$([guid]::NewGuid().ToString('N'))"
$tmp=[IO.Directory]::CreateDirectory("$dir/tmp").FullName
Set-Content -LiteralPath "$dir/server.properties" -Encoding ascii -Value @(
    'server-ip=127.0.0.1', 'server-port=0', 'level-name=world')
$opts=@(
    '-Xmx2500m','-XX:ActiveProcessorCount=6','-Dfile.encoding=UTF-8',"-Djava.io.tmpdir=$tmp",
    "-Drsl.mode=$Mode","-Drsl.runId=$Id","-Drsl.root=$dest","-Drsl.input=$inputRef",
    '-Drsl.rounds=3',"-Drsl.window=$Window",
    '-Dfabric.defaultModDistributionNamespace=official','-Dfabric.defaultMixinRemapType=static',
    "-Dfabric.gameJarPath=$($engine.Server)", "-Dfabric.addMods=$($engine.Mods -join [IO.Path]::PathSeparator)",
    '-Dfabric-api.gametest',"-Dfabric-api.gametest.report-file=$dir/gametest.xml"
)
$encoding=[Console]::OutputEncoding
Push-Location -LiteralPath $dir
try {
    if ([Console]::IsOutputRedirected) { [Console]::OutputEncoding=[Text.UTF8Encoding]::new($false) }
    Write-Host "$Id $Mode $dir"
    if ($World) {
        & $engine.Java "-Djava.io.tmpdir=$tmp" -cp "$root/tools/lib/*" dev.rsl.history.WorldCopy $World "$dir/world" "$out/world.json"
        if ($LASTEXITCODE) { throw "准备世界副本失败 $World" }
        $opts+="-Drsl.world=$out/world.json"
    }
    & $engine.Java @opts -cp $engine.Classpath $engine.MainClass nogui *> "$dir/launch.log"
    if ($LASTEXITCODE -or !(Test-Path -LiteralPath "$out/execution.json")) {
        Get-Content -LiteralPath "$dir/launch.log" -Tail 35 | Out-Host
        throw "运行失败，详见 $dir/launch.log"
    }
    Copy-Item -LiteralPath "$dir/gametest.xml" -Destination "$out/gametest.xml"
    Write-Host $out
} finally {
    if ([Console]::IsOutputRedirected) { [Console]::OutputEncoding=$encoding }
    Pop-Location
}
