#requires -Version 7.2
[CmdletBinding()]
param(
    [string]$Results="$PSScriptRoot/results",
    [string]$Report="$Results/costs.json",
    [string]$BenchmarkRoot=$Results
)
$ErrorActionPreference='Stop'
$archive=[IO.Compression.ZipFile]::OpenRead((Resolve-Path "$PSScriptRoot/../prototype.zip").Path)
function Read-RouteReference([string]$EntryName) {
    $reader=[IO.StreamReader]::new($archive.GetEntry($EntryName).Open())
    try {return $reader.ReadToEnd()} finally {$reader.Dispose()}
}
function Measure-RouteRows($Rows,[string]$Source) {
    foreach($g in ($Rows | Where-Object { $_.case -in @('parallel','weave','congested') } | Group-Object case,nets)) {
        $ordered=$g.Group | Sort-Object {[long]$_.total_ns}
        if($ordered.Count -ne 3 -or ($ordered | Where-Object {$_.outcome -ne 'STATIC_OK' -or $_.nets -ne $_.routed})) {
            throw "未得到三轮完整结果 $Source $($g.Name)"
        }
        $mid=$ordered[1]
        [ordered]@{
            source=$Source
            lanes=[int]$mid.nets
            category=$mid.case
            candidates=[int]$mid.candidates
            totalMedianMs=[double]$mid.total_ns/1e6
            routeMedianMs=[double]($ordered|Sort-Object {[long]$_.route_ns})[1].route_ns/1e6
            maxSampledHeapBytes=[long]($ordered|Measure-Object -Property heap_high_sample_bytes -Maximum).Maximum
            used=[long]$mid.used
            upper=[long]$mid.work_limit
            crossings=[int]$mid.crossings
            materials=[int]$mid.blocks
            ripups=[int]$mid.ripups
        }
    }
}
try {
    $legacy=Read-RouteReference 'benchmark/routes.csv' | ConvertFrom-Csv
    $current=Import-Csv "$BenchmarkRoot/benchmark/routes.csv"
    $stats=@(Measure-RouteRows $legacy 'prototype.zip')
    $stats+=@(Measure-RouteRows $current 'stage04')
    if($stats.Count -ne 30){throw '缺少阵列压测记录'}
    $maximum=($stats | ForEach-Object {$_.used} | Measure-Object -Maximum).Maximum
    $budget=[long]$current[0].work_limit
    $runs=foreach($src in @('prototype.zip','stage04')) {
        $scenes=@('array16','array16-repaired','alternate16','alternate16-repaired')
        if($src -eq 'prototype.zip'){$scenes+='crossing','array64','array256'}
        foreach($scene in $scenes) {
            if($src -eq 'prototype.zip') {
                $s=Read-RouteReference "$scene/summary.json" | ConvertFrom-Json
                $e=Read-RouteReference "$scene/execution.json" | ConvertFrom-Json
            }else{
                $s=Get-Content -Raw "$Results/$scene/summary.json" | ConvertFrom-Json
                $e=Get-Content -Raw "$Results/$scene/execution.json" | ConvertFrom-Json
            }
            if($s.runId -ne $e.runId -or ($s.simulationTicks+$s.priorWork) -ne $s.workAfterSimulation) {
                throw "计量记录不一致 $src $scene"
            }
            [ordered]@{
                source=$src
                runId=$s.runId
                candidateId=$s.candidateId
                lanes=$s.ports
                pattern=$s.pattern
                cases=$s.caseCount
                assertions=$s.assertions
                failed=$s.failedAssertions
                ticks=$s.simulationTicks
                windowMs=$s.measuredRunMs
                measuredGtPerSecond=$s.measuredTicksPerSecond
                sampledHeapBytes=$e.peakSampledHeapBytes
                before=$s.priorWork
                after=$s.workAfterSimulation
            }
        }
    }
    [ordered]@{
        budget=$budget
        maxStaticUsed=[long]$maximum
        remainingAfterTwoLargest=[long]($budget-2*$maximum)
        staticOnly=@(512,1024)
        static=$stats
        minecraft=$runs
    } | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $Report -Encoding utf8
    Write-Host "已核对 $($stats.Count) 组静态数据和 $($runs.Count) 次游戏记录，输出 $Report"
} finally {
    $archive.Dispose()
}
