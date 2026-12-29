#requires -Version 7.2
[CmdletBinding()]
param(
    [string]$JavaHome,
    [switch]$Offline,
    [switch]$VerifyOnly,
    [string]$Archive,
    [string]$Batch = (Get-Date -Format 'yyyyMMdd-HHmmss-fff')
)

$ErrorActionPreference = 'Stop'
$project = Split-Path $PSScriptRoot -Parent
$oldJava, $oldPath, $oldTemp, $oldTmp = $env:JAVA_HOME, $env:Path, $env:TEMP, $env:TMP
Push-Location -LiteralPath $project
try {
    $candidates = if ($JavaHome) { @($JavaHome) } else {
        @($env:JAVA_HOME) + @(Get-ChildItem -Path "$env:ProgramFiles\Eclipse Adoptium\jdk-25*" -Directory -ErrorAction SilentlyContinue | ForEach-Object FullName)
    }
    $jdk = $candidates | Where-Object {
        $_ -and (Test-Path -LiteralPath "$_\release") -and
        (Select-String -Quiet -LiteralPath "$_\release" -Pattern '^JAVA_VERSION="25[."]')
    } | Select-Object -First 1
    if (!$jdk) { throw '请用 -JavaHome 指定 JDK 25 的安装目录。' }
    $env:JAVA_HOME = $jdk
    $env:Path = "$jdk\bin;$oldPath"
    $work = ".lab/$Batch"
    $root = "$work/results"
    $logDir = "$work/logs"
    if ((Test-Path -LiteralPath $work) -or (Test-Path -LiteralPath ".lab/runs/$Batch")) {
        throw "本次批次目录已经存在。请使用新批次名以保留原记录。$work"
    }
    New-Item -ItemType Directory -Path $logDir -Force | Out-Null
    $env:TEMP = $env:TMP = (New-Item -ItemType Directory -Path "$work/temp" -Force).FullName
    $common = @('--console=plain', "-PrslBatch=$Batch", "-PrslDir=$root")
    if ($Offline) { $common += '--offline' }

    function Invoke-RslGradle {
        param([string]$StepName, [string[]]$Arguments)
        Write-Host "[$(Get-Date -Format HH:mm:ss)] $StepName"
        $log = "$logDir/$StepName.log"
        & .\gradlew.bat @common @Arguments *> $log
        if ($LASTEXITCODE) {
            Get-Content -LiteralPath $log -Tail 30 | Out-Host
            throw "Gradle 运行失败，详见 $log"
        }
    }

    function Invoke-RslRouter {
        param([string]$StepName, [string[]]$Arguments)
        Write-Host "[$(Get-Date -Format HH:mm:ss)] $StepName"
        $log = "$logDir/$StepName.log"
        & "$jdk\bin\java.exe" -Xmx1500m -cp rsl-compiler/build/classes/java/main dev.rsl.route.RouteBenchmark @Arguments *> $log
        if ($LASTEXITCODE) {
            Get-Content -LiteralPath $log -Tail 15 | Out-Host
            throw "布线失败，详见 $log"
        }
    }

    function Invoke-RslWorld {
        param([string]$Id, [string]$Mode = $Id, [string]$Source = 'baseline')
        $world = ".lab/runs/$Batch/$Id"
        New-Item -ItemType Directory -Path $world -Force | Out-Null
        $options = @("-PrslId=$Id", "-PrslMode=$Mode", "-PrslInput=$Source")
        if ($Mode -eq 'spawn') {
            Set-Content -LiteralPath "$world/options.txt" -Encoding utf8 -Value @(
                'soundCategory_master:0.0', 'renderDistance:6', 'simulationDistance:6',
                'pauseOnLostFocus:false', 'skipMultiplayerWarning:true', 'onboardAccessibility:false', 'enableVsync:false')
            $options += @(':rsl-fabric:runProbeClient', '-x', ':rsl-fabric:downloadAssets')
        } else {
            Set-Content -LiteralPath "$world/server.properties" -Encoding ascii -Value @(
                'server-ip=127.0.0.1', 'server-port=0', 'level-name=world')
            $options += ':rsl-fabric:runProbeServer'
        }
        Invoke-RslGradle $Id $options
        if ($Mode -ne 'spawn') {
            if (!(Test-Path -LiteralPath "$root/$Id/execution.json")) { throw "缺少测量记录 $Id" }
            Copy-Item -LiteralPath "$world/gametest.xml" -Destination "$root/$Id/gametest.xml"
        }
    }

    if ($VerifyOnly) {
        if (!$Archive) { $Archive = "$project/evidence/prototype.zip" }
        $destination = (New-Item -ItemType Directory -Path $root -Force).FullName
        [IO.Compression.ZipFile]::ExtractToDirectory((Resolve-Path -LiteralPath $Archive).Path, $destination)
    } else {
        Invoke-RslGradle 'compile' @(':rsl-compiler:classes', ':rsl-sim:classes', ':rsl-fabric:clientClasses')
        $sizes = '16,64,256,512,1024'
        Invoke-RslRouter 'scaling' @('--bench-only','--out',"$root/benchmark",'--runs','3','--budget','5000000','--sizes',$sizes)
        Invoke-RslRouter 'low-budget' @('--bench-only','--out',"$root/budget-10000",'--runs','1','--budget','10000','--sizes',$sizes)
        Invoke-RslRouter 'fixtures' @('--fixtures-only','--out',"$root/fixtures",'--budget','5000000')
        foreach ($id in 'baseline','resume','branch','branch-origin','missing','swap','probe-off') { Invoke-RslWorld $id }
        Invoke-RslWorld 'crossing' 'route' 'crossing'
        foreach ($parent in 'array16','alternate16') {
            Invoke-RslWorld $parent 'route' $parent
            $before = Get-Content -LiteralPath "$root/$parent/summary.json" -Raw | ConvertFrom-Json
            if ($before.result -ne 'FAIL' -or $before.feedbackRows -ne 1) { throw "$parent 没有产生预期的原生反馈" }
            Invoke-RslRouter "repair-$parent" @('--out',"$root/fixtures",'--feedback',"$root/$parent/feedback.tsv",
                '--parent',$parent,'--simulation-ticks',"$($before.simulationTicks)")
            Invoke-RslWorld "$parent-repaired" 'route' "$parent-repaired"
            if ($parent -eq 'array16') {
                $after = Get-Content -LiteralPath "$root/$parent-repaired/summary.json" -Raw | ConvertFrom-Json
                Invoke-RslRouter 'check-repair' @('--out',"$root/benchmark",'--verify-repair',"$root/fixtures",
                    '--simulation-ticks',"$($after.simulationTicks)")
            }
        }
        Invoke-RslWorld 'array64' 'route' 'array64'
        Invoke-RslWorld 'array256' 'route' 'array256'
        foreach ($id in 'afk','empty','spawn') { Invoke-RslWorld $id }
    }
    Invoke-RslGradle 'verify' @(':rsl-sim:checkPrototype')
    Write-Host "复核完成 $project\$root\verification.json"
    & "$PSScriptRoot/New-ProbeReport.ps1" -Results $root -Destination "$work/prototype.html"
    Write-Host "实测图表 $project\$work\prototype.html"
    if (!$VerifyOnly) {
        $zip = [IO.Path]::GetFullPath("$project/$work/prototype.zip")
        [IO.Compression.ZipFile]::CreateFromDirectory((Resolve-Path -LiteralPath $root).Path, $zip)
        Write-Host "证据包 $zip"
    }
} finally {
    Pop-Location
    $env:JAVA_HOME, $env:Path, $env:TEMP, $env:TMP = $oldJava, $oldPath, $oldTemp, $oldTmp
}
