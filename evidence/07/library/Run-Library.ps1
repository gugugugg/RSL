param([string]$JavaHome, [string]$GsonJar, [switch]$WithEmbedding,
      [string]$ModelRoot = ($env:OLLAMA_MODELS ?? "$HOME/.ollama/models"))

$ErrorActionPreference = 'Stop'
if (-not $JavaHome -and $env:JAVA_HOME -and (Test-Path -LiteralPath "$env:JAVA_HOME/release") -and
    (Select-String -Path "$env:JAVA_HOME/release" -Pattern '^JAVA_VERSION="25[."]')) {
    $JavaHome = $env:JAVA_HOME
}
if (-not $JavaHome) {
    $JavaHome = Get-ChildItem -LiteralPath "$env:ProgramFiles/Eclipse Adoptium" -Directory -Filter 'jdk-25*' |
        Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
}
if ($GsonJar) { $GsonJar = (Resolve-Path -LiteralPath $GsonJar).Path }

Push-Location (Join-Path $PSScriptRoot '../../..')
try {
    if (-not $GsonJar) {
        $GsonJar = 'rsl-tools/build/install/rsl/lib/gson-2.15.0.jar'
        if (-not (Test-Path -LiteralPath $GsonJar)) {
            $cache = $env:GRADLE_USER_HOME ?? "$HOME/.gradle"
            $GsonJar = Get-ChildItem -Path "$cache/caches/modules-2/files-2.1/com.google.code.gson/gson/2.15.0" -Filter 'gson-2.15.0.jar' -Recurse |
                Select-Object -First 1 -ExpandProperty FullName
        }
    }
    if (-not $GsonJar) { throw 'Specify -GsonJar with a local gson-2.15.0.jar' }
    $work = (New-Item -ItemType Directory -Path ".lab/library-$([guid]::NewGuid())").FullName
    $sources = @(Get-ChildItem -Path 'rsl-core/src/main/java','rsl-compiler/src/main/java','rsl-sim/src/main/java','rsl-tools/src/main/java' -Filter '*.java' -Recurse |
        Select-Object -ExpandProperty FullName)
    $sources += (Join-Path $PSScriptRoot 'LibraryCheck.java')
    & "$JavaHome/bin/javac.exe" -encoding UTF-8 --release 25 -proc:none -cp $GsonJar -d $work $sources
    if ($LASTEXITCODE) { throw "javac exit $LASTEXITCODE" }
    $out = Join-Path $work 'results'
    & "$JavaHome/bin/java.exe" '-Dstdout.encoding=UTF-8' -cp "$work;$GsonJar" LibraryCheck $out
    if ($LASTEXITCODE) { throw "LibraryCheck exit $LASTEXITCODE" }
    $calls = @(
        @{ query='史莱姆农场'; flags=@('--conditions','["slime chunk","natural spawning"]','--shape','17x10x16'); first='std.farm.SlimeFarm' },
        @{ query='HALFADDER'; flags=@('--interfaces','["Signal<Bool>"]','--maxWidth','9'); first='std.logic.HalfAdder' },
        @{ query='HALFADDER'; flags=@('--maxWidth','8'); first=$null }
    )
    foreach ($call in $calls) {
        $flags = $call.flags
        $json = & "$JavaHome/bin/java.exe" '-Dstdout.encoding=UTF-8' -cp "$work;$GsonJar" dev.rsl.tools.Main search $call.query --offline --project examples/twin --tier official --version '26.4.1' --packageVersion '0.1.0' --interfaceVersion '1.0' --json @flags
        if ($LASTEXITCODE) { throw "CLI search failed for $($call.query)" }
        $hits = ($json | ConvertFrom-Json -AsHashtable).results
        $actual = if ($hits.Count) { $hits[0].id } else { $null }
        if ($actual -ne $call.first) { throw "CLI search drift for $($call.query) $flags" }
    }
    Write-Output "CLI offline search PASS. $out"
    if ($WithEmbedding) {
        & "$PSScriptRoot/Check-Embedding.ps1" -Java "$JavaHome/bin/java.exe" -ClassPath "$work;$GsonJar" -OutDir $out -ModelRoot $ModelRoot
    }
}
finally {
    Pop-Location
}
