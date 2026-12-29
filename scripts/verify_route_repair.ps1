#requires -Version 7.2
[CmdletBinding(DefaultParameterSetName='Run')]
param(
    [Parameter(Mandatory,ParameterSetName='Run')][string]$Release,
    [Parameter(ParameterSetName='Run')][string]$JavaHome=$env:JAVA_HOME,
    [Parameter(ParameterSetName='Run')][switch]$Packaged,
    [Parameter(Mandatory,ParameterSetName='Archive')][string]$ValidatedProject,
    [Parameter(Mandatory,ParameterSetName='Archive')][string]$PolicyProject,
    [string]$WorkRoot
)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
if (!$WorkRoot) { $WorkRoot=Join-Path $root '.lab' }
$work=Join-Path ([IO.Path]::GetFullPath($WorkRoot)) ('route-repair-'+[guid]::NewGuid().ToString('N').Substring(0,8))
[IO.Directory]::CreateDirectory($work) | Out-Null
if ($PSCmdlet.ParameterSetName -eq 'Run') {
    $dist=(Resolve-Path -LiteralPath $Release).Path
    if ((Test-Path -LiteralPath "$dist/gradlew.bat") -or !(Test-Path -LiteralPath "$dist/scripts/Start-Engine.ps1")) {
        throw '请指定解包后的离线发行目录。'
    }
    if (!$JavaHome) { $JavaHome=Split-Path -Parent (Split-Path -Parent (Get-Command javac -CommandType Application).Source) }
    $ValidatedProject="$work/crossbar"
    $PolicyProject="$work/undeclared"
    $inputRoot=if ($Packaged) { $dist } else { $root }
    foreach ($to in $ValidatedProject,$PolicyProject) {
        [IO.Directory]::CreateDirectory($to) | Out-Null
        foreach ($name in 'rsl.lock','rsl.toml','src','profiles') {
            Copy-Item -LiteralPath "$inputRoot/examples/crossbar/$name" -Destination $to -Recurse
        }
    }
    $manifest=Get-Content -LiteralPath "$PolicyProject/rsl.toml" -Raw
    [IO.File]::WriteAllText("$PolicyProject/rsl.toml",($manifest -replace '(?m)^networks\s*=.*$',''))
    $classes=[IO.Directory]::CreateDirectory("$work/classes").FullName
    $cp="$classes$([IO.Path]::PathSeparator)$dist/tools/lib/*"
    $src=@()
    if (!$Packaged) {
        $src=foreach ($module in 'rsl-core','rsl-compiler','rsl-sim','rsl-tools') {
            (Get-ChildItem -LiteralPath "$root/$module/src/main/java" -File -Recurse -Filter '*.java').FullName
        }
    }
    $oldTmp,$oldTemp,$oldState=$env:TMP,$env:TEMP,$env:RSL_STATE_HOME
    try {
        $env:TMP=$env:TEMP=$work
        $env:RSL_STATE_HOME=Join-Path $work 'state'
        & "$JavaHome/bin/javac" -encoding UTF-8 -cp $cp -d $classes $src "$PSScriptRoot/verify_route_repair.java"
        if ($LASTEXITCODE) { throw '编译失败' }
        $javaArgs=@("-Drsl.home=$dist","-Drsl.library=$inputRoot/library","-Djava.io.tmpdir=$work",'-cp',$cp,'verify_route_repair')
        & "$JavaHome/bin/java" @javaArgs $PolicyProject "$root/evidence/04/results" --policy
        if ($LASTEXITCODE) { throw "工程权限复核失败 $work" }
        & "$JavaHome/bin/java" @javaArgs $ValidatedProject "$root/evidence/04/results"
        if ($LASTEXITCODE) { throw "局部改线复核失败 $work" }
    } finally {
        $env:TMP,$env:TEMP,$env:RSL_STATE_HOME=$oldTmp,$oldTemp,$oldState
    }
}

# Package the reports, frozen fixtures and candidate archives. The disposable server folders
# contain generated level data, which do not belong in reproducibility evidence.
$ValidatedProject=(Resolve-Path -LiteralPath $ValidatedProject).Path
$PolicyProject=(Resolve-Path -LiteralPath $PolicyProject).Path
function Read-RouteJob([string]$Project,[string]$Name) {
    $job=Get-Content -LiteralPath "$Project/$Name-job.json" -Raw | ConvertFrom-Json -AsHashtable
    if ($job.status -ne 'SUCCEEDED' -and !($job.status -eq 'FAILED' -and $job.result.status -eq 'ERROR')) {
        throw "$Name job did not complete"
    }
    return $job.result
}
$summary=Get-Content -LiteralPath "$ValidatedProject/verification.json" -Raw | ConvertFrom-Json -AsHashtable
$summary.scope='current-run'
foreach ($name in 'array16','alternate16') {
    $run=Read-RouteJob $ValidatedProject $name
    $matches=$summary[$name].matchedStimulusAndGeometry -or $summary[$name].matchesStage04
    if (!$summary[$name].matchedStimulusAndGeometry) { $summary.scope='history-only' }
    if ($run.status -ne 'PASS' -or $run.attempts.Count -ne 2 -or !$matches) {
        throw "Failed route verification $name"
    }
}
$summary.checks=[ordered]@{
    policy=(Read-RouteJob $PolicyProject 'undeclared').stopReason
    stale=(Read-RouteJob $ValidatedProject 'stale').stopReason
    unauthorized=(Read-RouteJob $ValidatedProject 'unauthorized').stopReason
    budget=(Read-RouteJob $ValidatedProject 'budget').status
}
if (($summary.checks.Values -join ',') -ne 'NOT_AUTHORIZED,STALE_REVISION,NOT_AUTHORIZED,BUDGET_EXHAUSTED') {
    throw 'Expected denials missing'
}
$summary | ConvertTo-Json -Depth 20 | Set-Content -LiteralPath "$work/verification.json" -Encoding utf8
$zip=[IO.Compression.ZipFile]::Open("$work/runs.zip",[IO.Compression.ZipArchiveMode]::Create)
try {
    foreach ($dir in $ValidatedProject,$PolicyProject) {
        $prefix=if ($dir -eq $ValidatedProject) { 'crossbar' } else { 'undeclared' }
        $inputs=Get-ChildItem -LiteralPath $dir -File | Where-Object Name -Match '^(rsl[.](toml|lock)|.*-(job|request)[.]json)$'
        $inputs+=Get-ChildItem -LiteralPath "$dir/src" -File -Recurse
        $inputs+=Get-ChildItem -LiteralPath "$dir/out/candidates" -Filter '*.rsbp' -Recurse -File
        if ($dir -eq $ValidatedProject) {
            foreach ($task in Get-ChildItem -LiteralPath "$dir/out/repairs/route-repair" -Directory) {
                $inputs+=Get-ChildItem -LiteralPath $task.FullName -File | Where-Object Extension -In '.json','.rsbp'
                foreach ($folder in Get-ChildItem -LiteralPath $task.FullName -Directory | Where-Object Name -Match '^(fixtures|run-.+)$') {
                    $inputs+=Get-ChildItem -LiteralPath $folder.FullName -File -Recurse
                }
            }
        }
        foreach ($file in $inputs) {
            $entry=$prefix+'/'+[IO.Path]::GetRelativePath($dir,$file.FullName).Replace('\','/')
            [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip,$file.FullName,$entry) | Out-Null
        }
    }
} finally { $zip.Dispose() }
Write-Output $work
