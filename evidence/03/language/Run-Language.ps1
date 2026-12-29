param([string]$JavaHome, [string]$GsonJar)
$ErrorActionPreference = 'Stop'
if (-not $JavaHome -and $env:JAVA_HOME -and
    (Get-Content -LiteralPath "$env:JAVA_HOME/release" -ErrorAction SilentlyContinue | Select-String -Pattern '^JAVA_VERSION="25[."]')) {
    $JavaHome = $env:JAVA_HOME
}
if (-not $JavaHome) {
    $JavaHome = Get-ChildItem -LiteralPath "$env:ProgramFiles\Eclipse Adoptium" -Directory -Filter 'jdk-25*' |
        Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
}
Push-Location (Join-Path $PSScriptRoot '../../..')
try {
    $out = New-Item -ItemType Directory -Path '.lab/language-recheck' -Force
    $sources = @(Get-ChildItem -LiteralPath 'rsl-compiler/src/main/java/dev/rsl/lang' -Filter '*.java' |
        Select-Object -ExpandProperty FullName)
    $sources += 'rsl-core/src/main/java/dev/rsl/core/Pos.java',
        'rsl-core/src/main/java/dev/rsl/space/Transform.java',
        'rsl-core/src/main/java/dev/rsl/space/Region.java',
        (Join-Path $PSScriptRoot 'LanguageCases.java')
    & "$JavaHome/bin/javac.exe" -Xlint:all -Werror -encoding UTF-8 --release 25 -d $out.FullName $sources
    if ($LASTEXITCODE) { throw "javac exit $LASTEXITCODE" }
    $file = Join-Path $out.FullName 'results.tsv'
    & "$JavaHome/bin/java.exe" '-Dstdout.encoding=UTF-8' -cp $out.FullName LanguageCases |
        Set-Content -LiteralPath $file -Encoding utf8NoBOM
    if ($LASTEXITCODE) { throw "See $file for failed expressions" }
    $rows = Import-Csv -LiteralPath $file -Delimiter ([char]9)
    Write-Output "$($rows.Count) cases passed. $file"

    if (-not $GsonJar) {
        $GsonJar = 'rsl-tools/build/install/rsl/lib/gson-2.15.0.jar'
        if (-not (Test-Path -LiteralPath $GsonJar)) {
            $cache = $env:GRADLE_USER_HOME ?? "$HOME/.gradle"
            $GsonJar = Get-ChildItem -Path "$cache/caches/modules-2/files-2.1/com.google.code.gson/gson/2.15.0" -Filter 'gson-2.15.0.jar' -Recurse |
                Select-Object -First 1 -ExpandProperty FullName
        }
    }
    if (-not $GsonJar -or -not (Test-Path -LiteralPath $GsonJar)) { throw 'Specify -GsonJar with a local gson-2.15.0.jar' }
    $integration = New-Item -ItemType Directory -Path (Join-Path $out.FullName 'integration') -Force
    $sources = @(Get-ChildItem -Path 'rsl-core/src/main/java','rsl-compiler/src/main/java' -Filter '*.java' -Recurse |
        Select-Object -ExpandProperty FullName)
    $sources += Join-Path $PSScriptRoot 'ExpansionCases.java'
    & "$JavaHome/bin/javac.exe" -encoding UTF-8 --release 25 -cp $GsonJar -d $integration.FullName $sources
    if ($LASTEXITCODE) { throw "javac exit $LASTEXITCODE" }
    $file = Join-Path $out.FullName 'expansion.tsv'
    & "$JavaHome/bin/java.exe" '-Dstdout.encoding=UTF-8' -cp "$($integration.FullName);$GsonJar" ExpansionCases |
        Set-Content -LiteralPath $file -Encoding utf8NoBOM
    if ($LASTEXITCODE) { throw "See $file for failed expansions" }
    $rows = Import-Csv -LiteralPath $file -Delimiter ([char]9)
    Write-Output "$($rows.Count) expansion cases passed. $file"
}
finally {
    Pop-Location
}
