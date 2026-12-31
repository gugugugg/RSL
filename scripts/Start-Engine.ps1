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
    [switch]$Offline,
    [Parameter(DontShow)][System.Collections.IDictionary]$TrialPlan
)
$ErrorActionPreference='Stop'
$clock=[Diagnostics.Stopwatch]::StartNew()
if ($Client) { throw '离线引擎用于 GameTest 服务端。图形客户端请使用源码工程的 Run-World.ps1 -Client。' }
$root=Split-Path -Parent $PSScriptRoot
$dest=[IO.Path]::GetFullPath($Results,(Get-Location).Path)
$inputRef=if (Test-Path -LiteralPath $InputPath) { (Resolve-Path -LiteralPath $InputPath).Path } else { $InputPath }
if ([IO.Path]::GetFileName($Id) -ne $Id -or $Id -in '.','..') { throw '运行号不能是路径' }
$out=Join-Path $dest $Id
if (Test-Path -LiteralPath "$out/execution.json") { throw "已有此运行号 $out" }
[IO.Directory]::CreateDirectory($out) | Out-Null
if ($env:RSL_DIRECT_ENGINE -eq '1' -and $null -eq $env:RSL_TRIAL_INDEX -and $Mode -eq 'execute' -and !$World -and $Window -eq 600) {
    . "$PSScriptRoot/engine/Engine-Files.ps1"
    $java=Get-RslEngineJava $JavaHome
    & $java '-Dfile.encoding=UTF-8' -cp "$root/tools/lib/*" dev.rsl.tools.NativeEngine $root $dest $inputRef $Id
    if ($LASTEXITCODE) { throw "运行失败，详见 $out/server.log" }
    Write-Host $out
    return
}
. "$PSScriptRoot/World-Trials.ps1"
if (!$TrialPlan) { $TrialPlan=Read-RslWorldPlan -InputRef $inputRef -Mode $Mode }
if (Invoke-RslTrialWorlds -Root $root -Launcher $PSCommandPath -Dest $dest -InputRef $inputRef -Id $Id -Mode $Mode -JavaHome $JavaHome -World $World -Offline:$Offline -Client:$Client -Window $Window -Plan $TrialPlan) { return }
$timing=[ordered]@{origin='Start-Engine.ps1';dispatched=$false}
try {
    $engine=& "$PSScriptRoot/Prepare-Engine.ps1" -JavaHome $JavaHome -PassThru
    $timing.dependenciesReadyMs=$clock.Elapsed.TotalMilliseconds
} catch {
    $timing | ConvertTo-Json | Set-Content -LiteralPath "$out/launcher-timing.json" -Encoding utf8NoBOM
    throw
}
if ($World) { $World=(Resolve-Path -LiteralPath $World).Path }
elseif ($Mode -in 'execute','batch') {
    $origin=$TrialPlan.conditions.world
    if ($origin.kind -in 'copy','backup','seed' -or $origin.overlays) { $World=Join-Path $inputRef 'scenario.json' }
}
$batch=if ($env:RSL_EXECUTION_BATCH -cmatch '^[a-f0-9]{32}$') { $env:RSL_EXECUTION_BATCH } else { [guid]::NewGuid().ToString('N') }
$dir=(New-Item -ItemType Directory -Path (Join-Path $dest ".engine/$batch")).FullName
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
    $timing.worldPreparedMs=$clock.Elapsed.TotalMilliseconds
    $timing.dispatched=$true
    & $engine.Java @opts -cp $engine.Classpath $engine.MainClass nogui *> "$dir/launch.log"
    $timing.processExitedMs=$clock.Elapsed.TotalMilliseconds
    if ($LASTEXITCODE -or !(Test-Path -LiteralPath "$out/execution.json")) {
        Get-Content -LiteralPath "$dir/launch.log" -Tail 35 | Out-Host
        throw "运行失败，详见 $dir/launch.log"
    }
    Copy-Item -LiteralPath "$dir/gametest.xml" -Destination "$out/gametest.xml"
    Write-Host $out
} finally {
    if ([Console]::IsOutputRedirected) { [Console]::OutputEncoding=$encoding }
    Pop-Location
    $timing | ConvertTo-Json | Set-Content -LiteralPath "$out/launcher-timing.json" -Encoding utf8NoBOM
}
