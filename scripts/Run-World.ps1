#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Results,
    [Parameter(Mandatory)][string]$Mode,
    [Parameter(Mandatory)][string]$Id,
    [string]$InputPath='baseline',
    [string]$World,
    [string]$JavaHome,
    [int]$Window,
    [switch]$Client,
    [switch]$Offline,
    [Parameter(DontShow)][System.Collections.IDictionary]$TrialPlan
)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
if (!(Test-Path -LiteralPath (Join-Path $root 'gradlew.bat'))) {
    & (Join-Path $PSScriptRoot 'Start-Engine.ps1') @PSBoundParameters
    return
}
$dest=[IO.Path]::GetFullPath($Results,(Get-Location).Path)
$inputRef=if (Test-Path -LiteralPath $InputPath) { (Resolve-Path -LiteralPath $InputPath).Path } else { $InputPath }
. "$PSScriptRoot/World-Trials.ps1"
if (!$TrialPlan) { $TrialPlan=Read-RslWorldPlan -InputRef $inputRef -Mode $Mode -Client:$Client }
if (Invoke-RslTrialWorlds -Root $root -Launcher $PSCommandPath -Dest $dest -InputRef $inputRef -Id $Id -Mode $Mode -JavaHome $JavaHome -World $World -Offline:$Offline -Client:$Client -Window $Window -Plan $TrialPlan) { return }
if ($World) { $World=(Resolve-Path -LiteralPath $World).Path }
elseif (!$Client -and $Mode -in 'execute','batch') {
    $origin=$TrialPlan.conditions.world
    if ($origin.kind -in 'copy','backup','seed' -or $origin.overlays) { $World=Join-Path $inputRef 'scenario.json' }
}
$oldJava,$oldPath,$oldTmp,$oldTemp=$env:JAVA_HOME,$env:Path,$env:TMP,$env:TEMP
Push-Location -LiteralPath $root
try {
    $homes = if ($JavaHome) { @($JavaHome) } else {
        @($env:JAVA_HOME) + @(Get-ChildItem -Path "$env:ProgramFiles\Eclipse Adoptium\jdk-25*" -Directory -ErrorAction SilentlyContinue | ForEach-Object FullName)
    }
    $jdk = $homes | Where-Object {
        $_ -and (Test-Path -LiteralPath "$_\release") -and
        (Select-String -Quiet -LiteralPath "$_\release" -Pattern '^JAVA_VERSION="25[."]')
    } | Select-Object -First 1
    if (!$jdk) { throw '需要 JDK 25，可传入 -JavaHome 指定目录' }
    $env:JAVA_HOME=$jdk
    $env:Path="$jdk\bin;$oldPath"
    if ([IO.Path]::GetFileName($Id) -ne $Id -or $Id -in '.','..') { throw '运行号不能是路径' }
    $batch=if ($env:RSL_EXECUTION_BATCH -cmatch '^[a-f0-9]{32}$') { $env:RSL_EXECUTION_BATCH } else { [guid]::NewGuid().ToString('N') }
    $dir=New-Item -ItemType Directory -Path ".lab/runs/$batch/$Id"
    $env:TMP=$env:TEMP=(New-Item -ItemType Directory -Path "$dir/tmp" -Force).FullName
    $out=Join-Path $dest $Id
    if (Test-Path -LiteralPath "$out/execution.json") { throw "已有此运行号 $out" }
    New-Item -ItemType Directory -Path $out -Force | Out-Null
    $options=@('--console=plain',"-PrslBatch=$batch","-PrslDir=$dest","-PrslId=$Id","-PrslMode=$Mode","-PrslInput=$inputRef")
    if ($Window) { $options+="-PrslWindow=$Window" }
    if ($Offline) { $options+='--offline' }
    if ($Client) {
        Set-Content -LiteralPath "$dir/options.txt" -Encoding utf8 -Value @(
           'soundCategory_master:0.0','renderDistance:6','simulationDistance:6','pauseOnLostFocus:false',
           'skipMultiplayerWarning:true','onboardAccessibility:false','enableVsync:false')
        $options+=@(':rsl-fabric:runProbeClient','-x',':rsl-fabric:downloadAssets')
    } else {
        Set-Content -LiteralPath "$dir/server.properties" -Encoding ascii -Value @(
            'server-ip=127.0.0.1', 'server-port=0', 'level-name=world')
        if ($World) {
            $options+="-PrslWorld=$World"
            $options+=':rsl-fabric:runProbeWorld'
        } else { $options+=':rsl-fabric:runProbeServer' }
    }
    Write-Host "$Id $Mode $dir"
    & .\gradlew.bat @options *> "$dir/launch.log"
    if ($LASTEXITCODE) {
        Get-Content -LiteralPath "$dir/launch.log" -Tail 35 | Out-Host
        throw "运行失败，详见 $dir/launch.log"
    }
    if (!$Client) {
        if (!(Test-Path -LiteralPath "$out/execution.json")) { throw "缺少运行记录 $out" }
        Copy-Item -LiteralPath "$dir/gametest.xml" -Destination "$out/gametest.xml"
    }
    Write-Host $out
} finally {
    $env:JAVA_HOME,$env:Path,$env:TMP,$env:TEMP=$oldJava,$oldPath,$oldTmp,$oldTemp
    Pop-Location
}
