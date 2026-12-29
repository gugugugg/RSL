#requires -Version 7.2
[CmdletBinding()]
param(
    [switch]$Capture,
    [switch]$Benchmark,
    [string]$Results,
    [string]$JavaHome = 'C:\Program Files\Eclipse Adoptium\jdk-25.0.2.10-hotspot',
    [string]$Gson
)
$ErrorActionPreference='Stop'
$PSNativeCommandUseErrorActionPreference=$true
$oldTmp,$oldTemp=$env:TMP,$env:TEMP
Push-Location (Split-Path (Split-Path $PSScriptRoot -Parent) -Parent)
try {
    $work=(New-Item -ItemType Directory -Path ".lab/layout-dev/run-$([guid]::NewGuid().ToString('N'))").FullName
    $env:TMP=$env:TEMP=$work
    if(!$Results) {$Results=if($Capture){"$work/results"}else{"$PSScriptRoot/results"}}
    $Results=[IO.Path]::GetFullPath($Results,(Get-Location).Path)
    if($Capture -and (Test-Path "$Results/crossbar/candidate.rsbp")){throw "请选择新的输出目录 $Results"}
    if(!$Gson) {
        $homeDir=if($env:GRADLE_USER_HOME){$env:GRADLE_USER_HOME}else{"$env:USERPROFILE/.gradle"}
        $Gson=Get-ChildItem "$homeDir/caches/modules-2/files-2.1/com.google.code.gson/gson/2.15.0" -Recurse -File -Filter gson-2.15.0.jar -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName
        if(!$Gson){$Gson='.lab/native-route/libs/gson-2.15.0.jar'}
    }
    $jar=(Resolve-Path $Gson).Path
    $classes=(New-Item -ItemType Directory -Path "$work/classes").FullName
    $java="$JavaHome/bin/java.exe"
    $cp="$classes;$jar"
    $src=(Get-ChildItem rsl-core/src/main/java,rsl-compiler/src/main/java -Recurse -Filter '*.java' -File).FullName
    & "$JavaHome/bin/javac.exe" -encoding UTF-8 -cp $jar -d $classes $src rsl-tools/src/main/java/dev/rsl/tools/Compile.java rsl-sim/src/main/java/dev/rsl/sim/Judge.java evidence/04/Stage04.java evidence/04/PlacementCases.java evidence/04/Verify04.java
    if($LASTEXITCODE){throw 'A04 编译失败'}
    if($Capture) {
        & $java -Xmx1200m -cp $cp Stage04 $Results compile
        if($LASTEXITCODE){throw '生成候选失败'}
        foreach($trial in @('array16','alternate16')) {
            & ./scripts/Run-World.ps1 -Offline -JavaHome $JavaHome -Results $Results -Mode route -Id $trial -InputPath $trial
        }
        & $java -Xmx1200m -cp $cp Stage04 $Results repair
        if($LASTEXITCODE){throw '反馈重布失败'}
        foreach($trial in @('array16-repaired','alternate16-repaired')) {
            & ./scripts/Run-World.ps1 -Offline -JavaHome $JavaHome -Results $Results -Mode route -Id $trial -InputPath $trial
        }
        & $java -Xmx1200m -cp $cp Stage04 $Results compare
        if($LASTEXITCODE){throw '全量复核失败'}
        & ./scripts/Run-World.ps1 -Offline -JavaHome $JavaHome -Results $Results -Mode execute -Id cascade-native -InputPath cascade
    }
    $report=if($Capture){$Results}else{$work}
    $benchRoot=if(Test-Path "$Results/benchmark/routes.csv"){$Results}else{"$PSScriptRoot/results"}
    if($Benchmark) {
        $benchRoot=$report
        & $java -Xmx1500m -cp $cp dev.rsl.route.RouteBenchmark --bench-only --out "$benchRoot/benchmark" --budget 5000000 --runs 3 --sizes 16,64,256,512,1024
        if($LASTEXITCODE){throw '基准失败'}
        & $java -Xmx1500m -cp $cp dev.rsl.route.RouteBenchmark --bench-only --out "$benchRoot/budget-10000" --budget 10000 --runs 1 --sizes 16,64,256,512,1024
        if($LASTEXITCODE){throw '预算对照失败'}
    }
    & $java -Xmx1200m -cp $cp Verify04 $Results "$report/verification.json"
    if($LASTEXITCODE){throw '原始记录验收失败'}
    & $java -Xmx1200m -cp $cp PlacementCases $Results "$work/current" "$report/checks"
    if($LASTEXITCODE){throw '布局用例失败'}
    $routes=Import-Csv "$benchRoot/benchmark/routes.csv"
    $limited=Import-Csv "$benchRoot/budget-10000/routes.csv"
    $checks=Import-Csv "$benchRoot/benchmark/checks.csv"
    if($routes.Count -ne 51 -or ($routes|Where-Object outcome -ne STATIC_OK) -or
       ($checks|Where-Object {$_.observed -ne $_.expected}) -or
       !($limited|Where-Object {$_.outcome -eq 'BUDGET_EXHAUSTED' -and $_.used -eq 10000 -and $_.candidates -eq 0})){
       throw '分级压测或退出条件不符'
    }
    & "$PSScriptRoot/Costs.ps1" -Results $Results -Report "$report/costs.json" -BenchmarkRoot $benchRoot
    Write-Host "已核对 $Results"
    Write-Host "报告目录 $report"
} finally {
    $env:TMP,$env:TEMP=$oldTmp,$oldTemp
    Pop-Location
}
