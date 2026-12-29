param([string]$JavaHome, [string]$GsonJar)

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
    $work = (New-Item -ItemType Directory -Path ".lab/space-$([guid]::NewGuid())").FullName
    $sources = @(Get-ChildItem -Path 'rsl-core/src/main/java','rsl-compiler/src/main/java' -Filter '*.java' -Recurse |
        Select-Object -ExpandProperty FullName)
    $sources += 'rsl-tools/src/main/java/dev/rsl/tools/Compile.java', (Join-Path $PSScriptRoot 'SpaceCases.java')
    & "$JavaHome/bin/javac.exe" -encoding UTF-8 --release 25 -proc:none -cp $GsonJar -d $work $sources
    if ($LASTEXITCODE) { throw "javac exit $LASTEXITCODE" }
    $out = Join-Path $work 'results'
    & "$JavaHome/bin/java.exe" '-Dstdout.encoding=UTF-8' -cp "$work;$GsonJar" SpaceCases $out
    if ($LASTEXITCODE) { throw "SpaceCases exit $LASTEXITCODE" }
}
finally {
    Pop-Location
}
