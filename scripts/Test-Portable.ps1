#requires -Version 7.2
<#
Restore the packaged, repaired TwinDelay in a new directory and check it with no external RSL library.
Use -ReplayOnly to compare the archived evidence without starting a game process.
#>
[CmdletBinding()]
param([string]$Destination,[switch]$ReplayOnly)
$ErrorActionPreference='Stop'
$base=Split-Path -Parent $PSScriptRoot
$exe=Join-Path $base 'rsl.bat'
$archive=Join-Path $base 'examples/twin-pass.rsproj'
if(!$Destination){$Destination=Join-Path $base "out/portable-$([guid]::NewGuid().ToString('N'))"}
$dest=[IO.Path]::GetFullPath($Destination,(Get-Location).Path)
if(Test-Path -LiteralPath $dest){throw "请使用一个新目录，以保留此前的运行 $dest"}
function Invoke-RslCli {
    $data=& $exe @args --json
    if ($LASTEXITCODE) { throw "RSL 执行失败 $LASTEXITCODE $data" }
    return $data|ConvertFrom-Json -Depth 100 -AsHashtable
}
function Compare-RslRecord($x,$y,[string]$field,[bool]$AcrossRuns=$false) {
    if ($x -is [Collections.IDictionary]) {
        if ($y -isnot [Collections.IDictionary] -or $x.Count -ne $y.Count) {throw "字段有变化 $field"}
        foreach($key in $x.Keys){
            if(!$y.Contains($key)){throw "缺失 $field.$key"}
            if ($AcrossRuns -and $key -ceq 'nativeTime' -and $x.Contains('gt') -and $x.Contains('phase') -and $x.Contains('seq')) { continue }
            Compare-RslRecord $x[$key] $y[$key] "$field.$key" $AcrossRuns
        }
    } elseif ($x -is [Array]) {
        if ($y -isnot [Array] -or $x.Length -ne $y.Length) {throw "记录数有变化 $field"}
        for($i=0;$i -lt $x.Length;$i++){Compare-RslRecord $x[$i] $y[$i] "$field[$i]" $AcrossRuns}
    } elseif ($x -cne $y) {throw "记录有变化 $field，原为 $x，现为 $y"}
}
function Read-RslObservation([string]$Folder) {
    $report=Get-Content -LiteralPath "$Folder/report.json" -Raw -Encoding utf8 | ConvertFrom-Json -AsHashtable -Depth 100
    $plain=Join-Path $Folder 'observations.json'
    $tag='observations.embedded/1'
    $embedded=$report.history.requiredCapabilities -ccontains $tag
    if($embedded -ne ($report.history.capabilities -ccontains $tag) -or $embedded -ne ($report.trace -ceq 'history.rsev')) {
        throw "观测载体声明不一致 $Folder"
    }
    if(!$embedded) {
        return Get-Content -LiteralPath $plain -Raw -Encoding utf8 | ConvertFrom-Json -AsHashtable -Depth 100
    }
    $file=[IO.File]::OpenRead("$Folder/history.rsev")
    try {
        $gzip=[IO.Compression.GZipStream]::new($file,[IO.Compression.CompressionMode]::Decompress)
        $reader=[IO.StreamReader]::new($gzip,[Text.Encoding]::UTF8)
        try { $record=$reader.ReadToEnd() | ConvertFrom-Json -AsHashtable -Depth 100 }
        finally { $reader.Dispose() }
    } finally { $file.Dispose() }
    Compare-RslRecord $report.history $record.index 'history'
    Compare-RslRecord $report.branch $record.branch 'branch'
    foreach($key in 'candidateId','designId','specId','planId','profileId','runId','advancedGt') {
        Compare-RslRecord $report[$key] $record.observations[$key] $key
    }
    if(Test-Path -LiteralPath $plain) {
        $copy=Get-Content -LiteralPath $plain -Raw -Encoding utf8 | ConvertFrom-Json -AsHashtable -Depth 100
        Compare-RslRecord $record.observations $copy 'observations'
    }
    return $record.observations
}
$oldLibrary=$env:RSL_LIBRARY
$enc=[Console]::OutputEncoding
try {
    [Console]::OutputEncoding=[Text.UTF8Encoding]::new($false)
    $env:RSL_LIBRARY=[IO.Directory]::CreateDirectory("$dest/empty-library").FullName
    $project="$dest/project"
    $bundle=Invoke-RslCli unpack $archive --out $project
    $bundle | ConvertTo-Json -Depth 15|Set-Content -LiteralPath "$dest/import.json" -Encoding utf8
    if ($bundle.missingDependencies.Count -or $bundle.missingFiles.Count) {throw "缺失依赖或文件，见 $dest/import.json"}
    $bp=Join-Path $project $bundle.blueprint
    $spec=Join-Path $project $bundle.spec
    $old=@(Get-ChildItem -LiteralPath "$project/out/runs" -Directory | Where-Object {
        $report=Join-Path $_.FullName 'report.json'
        if(Test-Path -LiteralPath $report) {
            $header=Get-Content -LiteralPath $report -Raw -Encoding utf8 | ConvertFrom-Json -AsHashtable -Depth 100
            $header.candidateId -ceq $bundle.candidateId -and $header.specId -ceq $bundle.specId -and $header.status -ceq 'PASS'
        }
    } | ForEach-Object FullName)
    if (!$old.Count) { throw '项目包没有与选中候选、规格相符的原生通过记录' }
    $old=$old[0]
    $prior=Invoke-RslCli test --blueprint $bp --spec $spec --report "$old/report.json"
    if($prior.status -cne 'PASS' -or $prior.candidateId -cne $bundle.candidateId){throw '原候选与归档判定不匹配'}
    $built=Invoke-RslCli compile --project $project --test Timing --out "$dest/recompile"
    $diff=Invoke-RslCli diff $bp $built.blueprint
    if (!$diff.Contains("physicalChanges") -or $diff.physicalChanges.Count -or $built.designId -cne $bundle.designId -or $built.specId -cne $bundle.specId){
        throw '导入项目与选定蓝图的物理状态、设计或验收编号不一致'
    }
    $result=[ordered]@{version='0.1.0'; source='examples/twin-pass.rsproj'; library='empty'; status='PASS'
        candidateId=$bundle.candidateId; specId=$bundle.specId; designId=$bundle.designId; profileId=$bundle.profileId
        originalRunId=$prior.runId; archivedVerdict=$prior.status; recompiledChanges=$diff.physicalChanges.Count
        recompiledCandidateId=$built.candidateId; native='NOT_RUN'}
    if (!$ReplayOnly) {
        $now=Invoke-RslCli test --project $project --blueprint $bundle.candidateId --spec $bundle.specId --results "$dest/runs" --offline
        foreach ($key in 'designId','candidateId','specId','profileId','planId','status'){
            if($now[$key] -cne $prior[$key]){throw "本轮结果与原记录不同 $key"}
        }
        if($now.runId -eq $prior.runId){throw '未取得独立运行号'}
        $former=Read-RslObservation $old
        $fresh=Read-RslObservation "$dest/runs/$($now.runId)"
        Compare-RslRecord $former.trials[0].samples $fresh.trials[0].samples 'samples' $true
        Compare-RslRecord $former.trials[0].events $fresh.trials[0].events 'events' $true
        Compare-RslRecord $prior.observedEdges $now.observedEdges 'observedEdges'
        $result.native=$now.status
        $result.runId=$now.runId
        $result.samples=$fresh.trials[0].samples.Count
        $result.events=$fresh.trials[0].events.Count
        $result.observedEdges=$now.observedEdges
        $result.runtimeProfile=$now.profileCheck.running
    }
    $result|ConvertTo-Json -Depth 8|Set-Content -LiteralPath "$dest/comparison.json" -Encoding utf8
    [pscustomobject]$result
    Write-Host "核对记录 $dest/comparison.json"
} finally {
    $env:RSL_LIBRARY=$oldLibrary
    [Console]::OutputEncoding=$enc
}
