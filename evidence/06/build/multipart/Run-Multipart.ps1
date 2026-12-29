#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$ReleaseRoot,
    [Parameter(Mandatory)][string]$Output,
    [string]$EngineHome=$env:RSL_ENGINE_HOME,
    [string]$JavaHome
)
$ErrorActionPreference='Stop'
$release = (Resolve-Path -LiteralPath $ReleaseRoot).Path
$dir = [IO.Path]::GetFullPath($Output,(Get-Location).Path)
if (Test-Path -LiteralPath $dir) { throw "请指定新测试目录 $dir" }
if (!$EngineHome) { throw '请指定已经准备好的离线引擎目录' }
$engine = & "$release/scripts/Prepare-Engine.ps1" -EngineHome $EngineHome -JavaHome $JavaHome -PassThru
$bin = Split-Path -Parent $engine.Java
$mods = $engine.Mods -join [IO.Path]::PathSeparator
$cp = @($engine.Classpath,$mods,"$release/tools/lib/*") -join [IO.Path]::PathSeparator
foreach ($name in 'classes','run/mods','run/tmp','results') {
    [IO.Directory]::CreateDirectory("$dir/$name") | Out-Null
}
& "$bin/javac" -encoding UTF-8 --release 25 -cp $cp -d "$dir/classes" "$PSScriptRoot/Multipart.java"
if ($LASTEXITCODE) { throw '测试模组编译失败' }
@{
    schemaVersion=1
    id='rsl_multipart_test'
    version='1.0.0'
    environment='server'
    entrypoints=@{ 'fabric-gametest'=@('check.Multipart') }
    depends=@{ rsl_probe='*' }
} | ConvertTo-Json -Depth 4 | Set-Content -Encoding utf8 -LiteralPath "$dir/classes/fabric.mod.json"
& "$bin/jar" --create --file "$dir/run/mods/multipart-test.jar" -C "$dir/classes" .
if ($LASTEXITCODE) { throw '生成测试模组失败' }
Set-Content -LiteralPath "$dir/run/server.properties" -Encoding ascii -Value @(
    'server-ip=127.0.0.1','server-port=0','level-name=world')
$options = @(
    '-Xmx2500m','-XX:ActiveProcessorCount=6','-Dfile.encoding=UTF-8',"-Djava.io.tmpdir=$dir/run/tmp",
    '-Drsl.mode=smoke','-Drsl.runId=smoke',"-Drsl.root=$dir/results",
    '-Dfabric.defaultModDistributionNamespace=official','-Dfabric.defaultMixinRemapType=static',
    "-Dfabric.gameJarPath=$($engine.Server)","-Dfabric.addMods=$mods",'-Dfabric-api.gametest',
    "-Dfabric-api.gametest.report-file=$dir/results/gametest.xml"
)
Push-Location -LiteralPath "$dir/run"
try {
    & $engine.Java @options -cp $engine.Classpath $engine.MainClass nogui *> "$dir/run/launch.log"
    if ($LASTEXITCODE -or !(Test-Path -LiteralPath "$dir/results/summary.json")) {
        Get-Content -LiteralPath "$dir/run/launch.log" -Tail 40 | Out-Host
        throw "分区施工实测失败，见 $dir/run/launch.log"
    }
    Get-Content -LiteralPath "$dir/results/summary.json" -Encoding utf8
} finally { Pop-Location }
