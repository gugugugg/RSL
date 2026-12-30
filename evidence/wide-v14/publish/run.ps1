param(
    [string]$Distribution='.lab/wide14/k02',
    [string]$Compiler='rsl-compiler/build/libs/rsl-compiler-0.1.0.jar',
    [string]$JdkHome=(Get-ChildItem "$env:ProgramFiles\Eclipse Adoptium\jdk-25*" -Directory | Select-Object -First 1 -ExpandProperty FullName)
)
$ErrorActionPreference='Stop'
$dist=(Resolve-Path $Distribution).Path
$lab=(New-Item -ItemType Directory -Force .lab/wide14/publish).FullName
$work=(New-Item -ItemType Directory -Path (Join-Path $lab (Get-Date -Format yyyyMMdd-HHmmss-fff))).FullName
$jdk=Join-Path $JdkHome 'bin'
$env:RSL_LIBRARY="$dist\library"
$env:RSL_HOME=$work
$env:RSL_STATE_HOME="$work\state"
foreach ($name in @('logic-lab','logic','berth')) {
    Copy-Item -LiteralPath "$dist\examples\$name" -Destination $work -Recurse
}
Copy-Item -LiteralPath "$work\logic\src\logic.rsl" -Destination "$work\logic-lab\src\logic.rsl"
$cp="$work\classes;$((Resolve-Path $Compiler).Path);$dist\tools\lib\*"
$tools='rsl-tools/src/main/java/dev/rsl/tools'
$source=@("$tools/Compile.java","$tools/Acceptance.java","$tools/CandidatePublication.java","$PSScriptRoot/PublicationProbe.java")
& "$jdk\javac.exe" '-J-Xmx160m' '-J-XX:ActiveProcessorCount=1' '-J-XX:TieredStopAtLevel=1' -proc:none -encoding UTF-8 -cp $cp -d "$work\classes" @source
if ($LASTEXITCODE) {throw "javac failed"}
$opts=@('-Xmx192m','-XX:ActiveProcessorCount=1','-XX:TieredStopAtLevel=1','-cp',$cp,'dev.rsl.tools.PublicationProbe',$work)
Write-Output "work=$work"
& "$jdk\java.exe" @opts halt
Write-Output "writerExit=$LASTEXITCODE"
if ($LASTEXITCODE -ne 57) {throw "halt not observed"}
& "$jdk\java.exe" @opts reopen
Write-Output "readerExit=$LASTEXITCODE"
exit $LASTEXITCODE
