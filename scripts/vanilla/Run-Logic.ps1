[CmdletBinding()]
param(
    [ValidateSet('gates','addcarry','register','state','quasi')]
    [string[]] $Cases = @('gates','addcarry','register','state','quasi'),
    [string] $ServerJar = '.lab/server.jar',
    [string] $JavaHome = $env:JAVA_HOME
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$archive = Join-Path $root 'evidence/03'
$bundlePath = (Resolve-Path -LiteralPath $ServerJar).Path
$java = if ($JavaHome) { Join-Path $JavaHome 'bin/java.exe' } else { (Get-Command java.exe).Source }
$javac = Join-Path (Split-Path -Parent $java) 'javac.exe'
$work = Join-Path $root ('.lab/vanilla-dev/logic-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
New-Item -ItemType Directory -Path $work | Out-Null
Write-Host "Logic GameTest $work"
$oldTemp = $env:TEMP
$oldTmp = $env:TMP
Push-Location -LiteralPath $work
try {
    $env:TEMP = $env:TMP = $work
    New-Item -ItemType Directory -Path 'lib','test' | Out-Null
    $bundle = [IO.Compression.ZipFile]::OpenRead($bundlePath)
    try {
        $server = $bundle.GetEntry('META-INF/versions/26.4.1/server-26.4.1.jar')
        if (!$server) { throw 'Expected the Minecraft 26.4.1 server bundle' }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($server, (Join-Path $work 'server.jar'))
        foreach ($entry in $bundle.Entries) {
            if ($entry.FullName -match '^META-INF/libraries/.+\.jar$') {
                [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $work "lib/$($entry.Name)"))
            }
        }
    } finally {
        $bundle.Dispose()
    }
    & $javac --release 25 -proc:none -encoding UTF-8 -cp 'server.jar;lib/*' -d test "$archive/LogicAcceptance.java" "$archive/quasi/QuasiAcceptance.java"
    if ($LASTEXITCODE) { throw 'Could not build GameTest functions' }
    $results = foreach ($name in $Cases) {
        $dir = New-Item -ItemType Directory -Path $name
        foreach ($file in @('circuit.json','test.json')) {
            Copy-Item -LiteralPath (Join-Path $archive "$name/$file") -Destination (Join-Path $dir.FullName $file)
        }
        Push-Location -LiteralPath $dir.FullName
        try {
            $main = if ($name -eq 'quasi') { 'QuasiAcceptance' } else { 'LogicAcceptance' }
            & $java '-Djava.awt.headless=true' '-Xmx2G' -cp '../test;../server.jar;../lib/*' $main 2>&1 |
                Tee-Object -FilePath 'vanilla.log' | Where-Object { $_ -notmatch ': \[[ _]\]$' } | Out-Host
            if ($LASTEXITCODE) { throw "GameTest failed in $($dir.FullName)" }
            $summary = Get-Content -LiteralPath 'summary.json' -Raw -Encoding UTF8 | ConvertFrom-Json
            if ($summary.result -ne 'PASS') { throw "Inspect $($dir.FullName)/summary.json" }
            $observed = Get-Content -LiteralPath 'waveform.tsv' -Encoding UTF8 | ForEach-Object { $_.Substring($_.IndexOf([char]9) + 1) }
            $original = Get-Content -LiteralPath "$archive/$name/waveform.tsv" -Encoding UTF8 | ForEach-Object { $_.Substring($_.IndexOf([char]9) + 1) }
            $same = [string]::Join([char]10,$observed) -ceq [string]::Join([char]10,$original)
            $record = [ordered]@{
                fixture=$name; result=$summary.result; candidateId=$summary.circuit.candidateId
                minecraft=$summary.minecraft; cells=$summary.machineCells; clicks=$summary.clicks; checks=$summary.checks
                samples=$observed.Count-1; identicalRelativeWaveform=$same
            }
            Write-Host "$name PASS $($summary.checks) checks, identical relative waveform = $same"
            $record
        } finally {
            Pop-Location
        }
    }
    ConvertTo-Json -InputObject @($results) -Depth 5 | Set-Content -LiteralPath 'replay.json' -Encoding UTF8
} finally {
    Pop-Location
    $env:TEMP = $oldTemp
    $env:TMP = $oldTmp
}
