param([string]$Release = '.lab/eighth release', [string]$JavaHome)
$ErrorActionPreference = 'Stop'
if (-not $JavaHome -and $env:JAVA_HOME -and (Test-Path -LiteralPath "$env:JAVA_HOME/release") -and
        (Select-String -Path "$env:JAVA_HOME/release" -Pattern '^JAVA_VERSION="25[."]')) { $JavaHome = $env:JAVA_HOME }
if (-not $JavaHome) {
    $JavaHome = Get-ChildItem -LiteralPath "$env:ProgramFiles/Eclipse Adoptium" -Directory -Filter 'jdk-25*' |
        Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
}
Push-Location (Join-Path $PSScriptRoot '../../..')
try {
    $inputRoot = (Resolve-Path -LiteralPath $Release).Path
    $work = (New-Item -ItemType Directory -Path ".lab/library-release-$([guid]::NewGuid())").FullName
    foreach ($name in 'tools/lib','library/official/rsl/std/0.1.0','examples/twin/rsl.toml','examples/twin/rsl.lock',
            'examples/twin/profiles/lab-fabric.json') {
        $target = Join-Path $work $name
        New-Item -ItemType Directory -Path (Split-Path -Parent $target) -Force | Out-Null
        Copy-Item -LiteralPath (Join-Path $inputRoot $name) -Destination $target -Recurse
    }
    Copy-Item -LiteralPath 'evidence/02/repair/profile.json' -Destination "$work/development.json"
    Copy-Item -LiteralPath "$PSScriptRoot/report.json" -Destination "$work/original.json"
    Push-Location $work
    try {
        & "$JavaHome/bin/javac.exe" -encoding UTF-8 --release 25 -proc:none -cp 'tools/lib/*' -d . "$PSScriptRoot/ReleaseCards.java"
        if ($LASTEXITCODE) { throw "javac exit $LASTEXITCODE" }
        & "$JavaHome/bin/java.exe" '-Dstdout.encoding=UTF-8' -cp '.;tools/lib/*' ReleaseCards
        if ($LASTEXITCODE) { throw "ReleaseCards exit $LASTEXITCODE" }
        Write-Output "Release cards PASS. $work/release.json"
    } finally { Pop-Location }
} finally { Pop-Location }
