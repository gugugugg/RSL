#requires -Version 7.2
[CmdletBinding()]
param(
    [string]$InputPath = 'scripts/fixtures/twin-fail/candidate.rsbp',
    [string]$Results = '.lab/client-preview/results',
    [string]$Id = 'preview',
    [switch]$BuildReview,
    [switch]$CrossReview,
    [string]$ModJar,
    [string]$JavaHome
)
$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
function Resolve-RslPath([string]$Value) { return [IO.Path]::GetFullPath($Value, $root) }
if ([IO.Path]::GetFileName($Id) -ne $Id -or $Id -in '', '.', '..') { throw '运行号必须是单个目录名。' }
$inputFile = Resolve-RslPath $InputPath
$resultRoot = Resolve-RslPath $Results
$runOutput = Join-Path $resultRoot $Id
if (-not (Test-Path -LiteralPath $inputFile -PathType Leaf)) { throw "候选不存在：$inputFile" }
if (Test-Path -LiteralPath $runOutput) { throw "运行结果已存在：$runOutput" }
$work = Join-Path $root ('.lab/client-preview/work-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path $work, (Join-Path $work 'tmp') | Out-Null
$export = Join-Path $work 'command.json'
$homes = if ($JavaHome) { @($JavaHome) } else { @($env:JAVA_HOME) + @(Get-ChildItem "$env:ProgramFiles/Eclipse Adoptium/jdk-25*" -Directory -ErrorAction SilentlyContinue | ForEach-Object FullName) }
$jdk = $homes | Where-Object { $_ -and (Test-Path -LiteralPath (Join-Path $_ 'release')) -and (Select-String -Quiet -LiteralPath (Join-Path $_ 'release') -Pattern '^JAVA_VERSION="25[.\"]') } | Select-Object -First 1
if (-not $jdk) { throw '需要 JDK 25；可用 -JavaHome 指定。' }
$oldJava, $oldPath = $env:JAVA_HOME, $env:Path
try {
    $env:JAVA_HOME = $jdk; $env:Path = (Join-Path $jdk 'bin') + [IO.Path]::PathSeparator + $oldPath
    Push-Location -LiteralPath $root
    try {
        $options = @('--offline','--console=plain','--init-script',(Join-Path $PSScriptRoot 'export.gradle'),
            "-PrslClientExport=$export", "-PrslId=$Id", '-PrslMode=preview', "-PrslDir=$resultRoot", "-PrslInput=$inputFile",
            ':rsl-fabric:exportRslClientCommand', '-x', ':rsl-fabric:downloadAssets')
        & (Join-Path $root 'gradlew.bat') @options
        if ($LASTEXITCODE) { throw '离线编译或启动参数导出失败。' }
    } finally { Pop-Location }
} finally { $env:JAVA_HOME, $env:Path = $oldJava, $oldPath }
$command = Get-Content -LiteralPath $export -Raw | ConvertFrom-Json -AsHashtable
$dli = @($command.jvm | Where-Object { $_ -like '-Dfabric.dli.config=*' })
if ($dli.Count -ne 1) { throw '无法定位 Fabric 启动配置。' }
$configPath = $dli[0].Substring('-Dfabric.dli.config='.Length)
$lines = @(Get-Content -LiteralPath $configPath)
$assetFlag = [array]::IndexOf($lines, "`t--assetsDir")
$indexFlag = [array]::IndexOf($lines, "`t--assetIndex")
if ($assetFlag -lt 0 -or $indexFlag -lt 0) { throw 'Fabric 启动配置缺少资源索引。' }
$originalAssets = $lines[$assetFlag+1].Trim(); $indexName = $lines[$indexFlag+1].Trim()
$assetIndex = Get-Content -LiteralPath (Join-Path $originalAssets "indexes/$indexName.json") -Raw | ConvertFrom-Json -AsHashtable
$objects = @{}
foreach ($key in $assetIndex.objects.Keys) {
    $entry = $assetIndex.objects[$key]; $hash = [string]$entry.hash
    if (Test-Path -LiteralPath (Join-Path $originalAssets "objects/$($hash.Substring(0,2))/$hash") -PathType Leaf) { $objects[$key] = $entry }
}
$assetIndex.objects = $objects
$assets = Join-Path $work 'assets'; New-Item -ItemType Directory -Force -Path (Join-Path $assets 'indexes') | Out-Null
$assetIndex | ConvertTo-Json -Depth 32 -Compress | Set-Content -Encoding utf8NoBOM -LiteralPath (Join-Path $assets "indexes/$indexName.json")
New-Item -ItemType Junction -Path (Join-Path $assets 'objects') -Target (Join-Path $originalAssets 'objects') | Out-Null
$lines[$assetFlag+1] = "`t$assets"
if ($ModJar) {
    $releaseJar = Resolve-RslPath $ModJar
    if (-not (Test-Path -LiteralPath $releaseJar -PathType Leaf)) { throw "模组 JAR 不存在：$releaseJar" }
    $lines = @($lines | Where-Object { $_ -notlike "`tfabric.classPathGroups=*" })
    $excluded = @((Join-Path $root 'rsl-fabric/build'), (Join-Path $root 'rsl-core/build'))
    $command.cp = (($command.cp -split [regex]::Escape([string][IO.Path]::PathSeparator)) | Where-Object {
        $entry = $_; -not ($excluded | Where-Object { $entry.StartsWith($_, [StringComparison]::OrdinalIgnoreCase) })
    }) -join [IO.Path]::PathSeparator
}
$isolatedConfig = Join-Path $work 'launch.cfg'; $lines | Set-Content -Encoding utf8NoBOM -LiteralPath $isolatedConfig
$runDir = Join-Path $work 'world'; New-Item -ItemType Directory -Force -Path $runDir | Out-Null
@('soundCategory_master:0.0','renderDistance:6','simulationDistance:6','pauseOnLostFocus:false','skipMultiplayerWarning:true','onboardAccessibility:false','enableVsync:false') | Set-Content -Encoding utf8NoBOM -LiteralPath (Join-Path $runDir 'options.txt')
New-Item -ItemType Directory -Force -Path $runOutput | Out-Null
$start = [Diagnostics.ProcessStartInfo]::new(); $start.FileName = Join-Path $jdk 'bin/java.exe'; $start.WorkingDirectory=$runDir
$start.UseShellExecute=$false; $start.CreateNoWindow=$true; $start.RedirectStandardOutput=$true; $start.RedirectStandardError=$true
$start.Environment['TMP'] = Join-Path $work 'tmp'; $start.Environment['TEMP'] = Join-Path $work 'tmp'
foreach ($arg in $command.jvm) { if ($arg -like '-Dfabric.dli.config=*') { $start.ArgumentList.Add("-Dfabric.dli.config=$isolatedConfig") } else { $start.ArgumentList.Add([string]$arg) } }
if ($ModJar) { $start.ArgumentList.Add("-Dfabric.addMods=$releaseJar") }
if ($BuildReview) { $start.ArgumentList.Add('-Drsl.buildReview=true') }
if ($CrossReview) { $start.ArgumentList.Add('-Drsl.crossReview=true') }
$start.ArgumentList.Add('-cp'); $start.ArgumentList.Add([string]$command.cp); $start.ArgumentList.Add([string]$command.main)
foreach ($arg in $command.args) { $start.ArgumentList.Add([string]$arg) }
@{ input = $inputFile; modJar = $(if ($ModJar) { $releaseJar } else { $null }); classpath = @($command.cp -split [regex]::Escape([string][IO.Path]::PathSeparator)); launchConfig = $isolatedConfig; assetsIndex = $indexName } |
    ConvertTo-Json -Depth 8 | Set-Content -Encoding utf8NoBOM -LiteralPath (Join-Path $runOutput 'runtime.json')
$process = [Diagnostics.Process]::new(); $process.StartInfo = $start
if (-not $process.Start()) { throw '无法启动隔离客户端。' }
$stdout = $process.StandardOutput.ReadToEndAsync(); $stderr = $process.StandardError.ReadToEndAsync(); $process.WaitForExit()
[IO.File]::WriteAllText((Join-Path $runOutput 'client.log'), $stdout.Result + "`n" + $stderr.Result, [Text.UTF8Encoding]::new($false))
if ($process.ExitCode -ne 0) { throw "客户端测试失败：$(Join-Path $runOutput 'client.log')" }
Write-Host "客户端证据：$runOutput"
