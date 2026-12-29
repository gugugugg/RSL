#requires -Version 7.2
[CmdletBinding()]
param(
    [string] $RslRoot = (Split-Path -Parent $PSScriptRoot),
    [string] $JavaHome = $env:JAVA_HOME,
    [string] $Classes,
    [string] $Project,
    [string] $WorkRoot,
    [switch] $Screening
)
$ErrorActionPreference = 'Stop'
$RslRoot = (Resolve-Path -LiteralPath $RslRoot).Path
if (!$Project) { $Project = Join-Path $RslRoot 'examples/implementation' }
if (!$WorkRoot) { $WorkRoot = Join-Path $RslRoot '.lab/impl-dev' }
$java = if ($JavaHome) { Join-Path $JavaHome 'bin/java.exe' } else { (Get-Command java.exe).Source }
$lib = Join-Path $RslRoot 'tools/lib'
if (!(Test-Path -LiteralPath $lib)) { $lib = Join-Path $RslRoot 'rsl-tools/build/install/rsl/lib' }
$cp = Join-Path $lib '*'
if ($Classes) { $cp = (Resolve-Path -LiteralPath $Classes).Path + [IO.Path]::PathSeparator + $cp }
$run = (New-Item -ItemType Directory -Path (Join-Path $WorkRoot ('implementation-' + [guid]::NewGuid().ToString('N')))).FullName
$fixture = (New-Item -ItemType Directory -Path "$run/fixture").FullName
foreach ($name in @('rsl.toml','rsl.lock','src','profiles')) {
    Copy-Item -LiteralPath (Join-Path $Project $name) -Destination (Join-Path $fixture $name) -Recurse
}
if ($Screening) {
    # Independent fixture with two declared candidates that cannot meet the existing contract.
    $manifest = Get-Content -LiteralPath "$fixture/rsl.toml" -Raw -Encoding UTF8
    $manifest.Replace('b.Fast,b.Slow','b.Lagging,b.Moved,b.Slow') |
        Set-Content -LiteralPath "$fixture/rsl.toml" -Encoding utf8NoBOM -NoNewline
    @'

impl Lagging for DelayLine {
    self[0..<4, 0, 0] = mc.stone
    self[0, 1, 0] = mc.redstone_wire
    self[1, 1, 0] = repeater(output = +X, delay = 3rt)
    self[2, 1, 0] = repeater(output = +X, delay = 3rt)
    self[3, 1, 0] = mc.redstone_wire
    input src: Signal<Bool> at self[0, 1, 0] face -X
    output dst: Signal<Bool> at self[3, 1, 0] face +X
}

impl Moved for DelayLine {
    self[0..<4, 0, 0] = mc.stone
    self[0, 1, 0] = mc.redstone_wire
    self[1, 1, 0] = repeater(output = +X, delay = 4rt)
    self[2, 1, 0] = mc.redstone_wire
    input src: Signal<Bool> at self[0, 1, 0] face -X
    output dst: Signal<Bool> at self[2, 1, 0] face +X
}
'@ | Add-Content -LiteralPath "$fixture/src/pair.rsl" -Encoding utf8NoBOM
}

function Write-ImplementationJson($Object, [string]$Path) {
    ConvertTo-Json -InputObject $Object -Depth 70 | Set-Content -LiteralPath $Path -Encoding utf8NoBOM
}
function Invoke-ImplementationApi([string]$Step, [string]$Operation, [System.Collections.IDictionary]$Arguments) {
    $file = Join-Path $run "$Step.request.json"
    Write-ImplementationJson $Arguments $file
    $text = & $java '-Dfile.encoding=UTF-8' "-Djava.io.tmpdir=$run" "-Drsl.home=$RslRoot" "-Drsl.library=$RslRoot/library" -cp $cp dev.rsl.tools.Main api $Operation "@$file" --json
    $code = $LASTEXITCODE
    $text | Set-Content -LiteralPath "$run/$Step.json" -Encoding utf8NoBOM
    $answer = $text | ConvertFrom-Json -AsHashtable -Depth 80
    if (!$answer.status) { throw "No status from $Operation. Inspect $run/$Step.json" }
    Write-Host "$Step $($answer.status) $($answer.stopReason) (exit $code)"
    return $answer
}
function Get-ImplementationFiles([string]$Path) {
    Get-ChildItem -LiteralPath $Path -File -Recurse | Sort-Object FullName | ForEach-Object {
        "$($_.FullName.Substring($Path.Length)) $($_.Length) $($_.LastWriteTimeUtc.Ticks)"
    }
}
Write-Host "Implementation verification $run"
$parent = Invoke-ImplementationApi 'compile' 'design_compile' @{project=$fixture;test='Timing';out="$fixture/out/before"}
if ($parent.status -ne 'STATIC_OK') { throw "Cannot compile $run/compile.json" }
$before = Invoke-ImplementationApi 'before' 'sim_run' @{project=$fixture;blueprint=$parent.blueprint;spec=$parent.spec;offline=$true}
if ($before.status -ne 'FAIL' -or $before.observedEdges.'default.outA.firstRise' -ne 8 -or
        $before.observedEdges.'default.outB.firstRise' -ne 10 -or $before.diagnostics[0].code -ne 'TIMING_LATE') {
    throw 'The original timing failure did not occur'
}
$request = @{
    project=$fixture; blueprint=$parent.blueprint; report=$before.report; instance='b'
    baseRevision=$parent.revision; spec=$parent.spec; implementations=@('b.Fast')
}
if ($Screening) {
    $initial = @(Get-ImplementationFiles $fixture)
    $request.implementations = @('Lagging','Moved')
    $answer = Invoke-ImplementationApi 'screening' 'design_impl_repair' $request
    if ($answer.status -ne 'FAIL' -or $answer.stopReason -ne 'NO_SATISFYING_IMPLEMENTATION' -or
            $answer.runs.Count -ne 1 -or $answer.runs[0].status -ne 'FAIL' -or $answer.blueprint -or
            $answer.attempts.Count -ne 2 -or $answer.attempts[0].rejected -ne 'TIMING_UNSAT' -or
            $answer.attempts[0].timing.estimatedGt -ne 12 -or $answer.attempts[1].rejected -ne 'OUT_OF_SCOPE_CHANGE') {
        throw "Unexpected screening result. Inspect $run/screening.json"
    }
    if (Compare-Object $initial @(Get-ImplementationFiles $fixture)) { throw 'Input project was modified' }
    Write-Host "Verified rejection of both incompatible implementations in $run"
    return
}
$spec = Get-Content -LiteralPath $parent.spec -Raw -Encoding UTF8 | ConvertFrom-Json -AsHashtable
$spec.trials[0].duration++
Write-ImplementationJson $spec "$fixture/out/changed-spec.json"
$report = Get-Content -LiteralPath $before.report -Raw -Encoding UTF8 | ConvertFrom-Json -AsHashtable
$report.diagnostics[0].observedGt=8
$changedReport = Join-Path (Split-Path -Parent $before.report) 'changed-report.json'
Write-ImplementationJson $report $changedReport
$initial = @(Get-ImplementationFiles $fixture)
$guards = [ordered]@{
    wrongInstance = @(@{instance='a'}, 'NOT_AUTHORIZED')
    wrongImplementation = @(@{implementations=@('NotListed')}, 'NOT_AUTHORIZED')
    noChange = @(@{implementations=@('b.Slow')}, 'NO_AUTHORIZED_ALTERNATIVE')
    stale = @(@{baseRevision='rev-previous'}, 'STALE_REVISION')
    changedSpec = @(@{spec="$fixture/out/changed-spec.json"}, 'CHANGED_SPEC')
    changedReport = @(@{report=$changedReport}, 'REPORT_MISMATCH')
    costLimit = @(@{budget=@{work=1}}, 'BUDGET_EXHAUSTED')
}
$validated = [ordered]@{}
foreach ($key in $guards.Keys) {
    $negative = $request.Clone()
    foreach ($field in $guards[$key][0].Keys) { $negative[$field]=$guards[$key][0][$field] }
    $answer = Invoke-ImplementationApi $key 'design_impl_repair' $negative
    if ($answer.code -ne $guards[$key][1] -or $answer.blueprint -or $answer.runs.Count) {
        throw "Expected $($guards[$key][1]) with no alternative or new run. Inspect $run/$key.json"
    }
    $validated[$key]=$answer.code
}
$short = $request.Clone()
$short.budget = @{simulationTicks=24}
$limited = Invoke-ImplementationApi 'simulationLimit' 'design_impl_repair' $short
if ($limited.status -ne 'BUDGET_EXHAUSTED' -or $limited.runs.Count -ne 1 -or
        $limited.runs[0].status -ne 'FAIL' -or $limited.work.counts.SIMULATION -ne 24 -or $limited.blueprint) {
    throw 'The simulation limit must cover replay and retest together'
}
$validated['simulationLimit']=$limited.status
$answer = Invoke-ImplementationApi 'repair' 'design_impl_repair' $request
if ($answer.status -ne 'PASS' -or $answer.parentId -ne $parent.candidateId -or $answer.from -ne 'Slow' -or
        $answer.to -ne 'Fast' -or $answer.specId -ne $parent.specId -or $answer.revision -eq $parent.revision -or
        $answer.runs.Count -ne 3 -or $answer.runs[0].status -ne 'FAIL' -or $answer.runs[1].status -ne 'PASS' -or
        $answer.runs[2].status -ne 'PASS' -or $answer.runs[2].test -notlike '*.Isolation' -or
        $answer.runs[1].observedEdges.'default.outA.firstRise' -ne 8 -or $answer.runs[1].observedEdges.'default.outB.firstRise' -ne 8 -or
        $answer.work.counts.SIMULATION -ne 85 -or $answer.physicalChanges.Count -ne 2) {
    throw "Unexpected implementation repair. Inspect $run/repair.json"
}
$ids = @($before.runId) + @($answer.runs | ForEach-Object { $_.runId })
if (@($ids | Sort-Object -Unique).Count -ne 4) { throw 'Expected four independent full runs' }
$dir = Split-Path -Parent $answer.blueprint
$edits = Get-Content -LiteralPath "$dir/edits.json" -Raw -Encoding UTF8 | ConvertFrom-Json -AsHashtable
$previous = Get-Content -LiteralPath "$fixture/src/pair.rsl" -Raw -Encoding UTF8
if ($edits.Count -ne 1 -or $edits.'src/pair.rsl' -cne $previous.Replace('using Slow','using Fast')) {
    throw 'Edit is not restricted to the authorized using site'
}
if (Compare-Object $initial @(Get-ImplementationFiles $fixture)) { throw 'Input project was modified' }
$summary = [ordered]@{
    status='PASS'; inputProjectUnchanged=$true; originalRunId=$before.runId
    initialEdges=$before.observedEdges; repairedEdges=$answer.runs[1].observedEdges
    sourceChange=$answer.sourceChange; guards=$validated
    candidateId=$answer.candidateId; parentId=$answer.parentId; runs=$answer.runs
    work=$answer.work; repairReport=$answer.report
}
Write-ImplementationJson $summary "$run/verification.json"
Write-Host "Verified $run/verification.json"
