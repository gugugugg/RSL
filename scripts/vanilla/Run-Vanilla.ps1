[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $Adder,
    [Parameter(Mandatory)] [string] $Counter,
    [string] $ServerJar = '.lab/server.jar',
    [string] $JavaHome = $env:JAVA_HOME
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$jar = (Resolve-Path -LiteralPath $ServerJar).Path
$adderPath = (Resolve-Path -LiteralPath $Adder).Path
$counterPath = (Resolve-Path -LiteralPath $Counter).Path
$java = if ($JavaHome) { Join-Path $JavaHome 'bin/java.exe' } else { (Get-Command java.exe).Source }
$javac = Join-Path (Split-Path -Parent $java) 'javac.exe'
$work = Join-Path $root '.lab/vanilla-dev'
$run = Join-Path $work ('run-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
New-Item -ItemType Directory -Path $run | Out-Null
Write-Host "Vanilla acceptance run $run"
Copy-Item -LiteralPath $adderPath -Destination (Join-Path $run 'adder.rsbp')
Copy-Item -LiteralPath $counterPath -Destination (Join-Path $run 'counter.rsbp')
$oldTemp = $env:TEMP
$oldTmp = $env:TMP
Push-Location -LiteralPath $run
try {
    $env:TEMP = $env:TMP = $run
    New-Item -ItemType Directory -Path 'lib','exporter','test' | Out-Null
    $bundle = [IO.Compression.ZipFile]::OpenRead($jar)
    try {
        $entries = $bundle.Entries | Where-Object { $_.FullName -match '^META-INF/libraries/.+\.jar$' }
        foreach ($entry in $entries) {
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $run "lib/$($entry.Name)"))
        }
        $server = $bundle.GetEntry('META-INF/versions/26.4.1/server-26.4.1.jar')
        if (!$server) { throw 'Expected the Minecraft 26.4.1 server bundle' }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($server, (Join-Path $run 'server.jar'))
    } finally {
        $bundle.Dispose()
    }
    $core = Join-Path $root 'rsl-core/src/main/java/dev/rsl/core'
    $sources = @('Pos', 'Json', 'Blueprint', 'ArchiveSection', 'Semantics', 'Scenario', 'BlueprintIO') | ForEach-Object {
        Join-Path $core "$_.java"
    }
    & $javac --release 25 -proc:none -encoding UTF-8 -cp 'lib/*' -d exporter $sources "$PSScriptRoot/ExportCircuit.java"
    if ($LASTEXITCODE) { throw 'Could not build blueprint exporter' }
    & $java -cp 'exporter;lib/*' ExportCircuit $run
    if ($LASTEXITCODE) { throw 'Could not read circuit archives' }
    & $javac --release 25 -proc:none -encoding UTF-8 -cp 'server.jar;lib/*' -d test "$PSScriptRoot/VanillaAcceptance.java"
    if ($LASTEXITCODE) { throw 'Could not build vanilla GameTest function' }
    & $java '-Djava.awt.headless=true' '-Xmx2G' -cp 'test;server.jar;lib/*' VanillaAcceptance 2>&1 |
        Tee-Object -FilePath 'vanilla.log' | Where-Object { $_ -notmatch ': \[[ _]\]$' }
    if ($LASTEXITCODE) { throw "Vanilla GameTest failed in $run" }
    $result = Get-Content -Raw -LiteralPath 'summary.json' | ConvertFrom-Json
    if ($result.result -ne 'PASS') { throw "See $run/summary.json" }
    Write-Host "PASS $run/summary.json"
} finally {
    Pop-Location
    $env:TEMP = $oldTemp
    $env:TMP = $oldTmp
}
