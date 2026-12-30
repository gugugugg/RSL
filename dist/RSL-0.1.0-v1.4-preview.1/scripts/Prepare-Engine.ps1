#requires -Version 7.2
<#
Resolve the server installed in the current user's Loom and Gradle caches.
This only reads local manifests and paths. No game files go into the distribution.
#>
[CmdletBinding()]
param([string]$JavaHome, [string]$GradleHome=$env:GRADLE_USER_HOME, [switch]$PassThru, [switch]$AsJson,
      [string]$EngineHome=$env:RSL_ENGINE_HOME)
$ErrorActionPreference='Stop'
if ($AsJson) {
    [Console]::OutputEncoding=[Text.UTF8Encoding]::new($false)
    & $PSCommandPath -JavaHome $JavaHome -GradleHome $GradleHome -EngineHome $EngineHome -PassThru |
        ConvertTo-Json -Depth 4 -Compress
    return
}
if($EngineHome) {
    $resolved=& "$PSScriptRoot/engine/Resolve-Engine.ps1" -EngineHome $EngineHome -JavaHome $JavaHome
    if ($PassThru) { return $resolved }
    Write-Output "Java 25  $($resolved.Java)" "Minecraft 26.4.1  $($resolved.Server)" "RSL_ENGINE_HOME  $EngineHome"
    $resolved.Mods
    return
}
$root=Split-Path -Parent $PSScriptRoot
if (!$GradleHome) { $GradleHome=Join-Path $HOME '.gradle' }
$cache=[IO.Path]::GetFullPath((Join-Path $GradleHome 'caches'), (Get-Location).Path)
$modules=Join-Path $cache 'modules-2/files-2.1'
$game=Join-Path $cache 'fabric-loom/26.4.1'

function Read-RslJarEntry([string]$Jar, [string]$Entry) {
    $zip=[IO.Compression.ZipFile]::OpenRead($Jar)
    try {
        $item=$zip.GetEntry($Entry)
        if (!$item) { return }
        $text=[IO.StreamReader]::new($item.Open())
        try { $text.ReadToEnd() } finally { $text.Dispose() }
    } finally { $zip.Dispose() }
}

function Find-RslModule([string]$Coordinate, [string]$File) {
    $group,$artifact,$version=$Coordinate.Split(':')[0..2]
    if (!$File) { $File="$artifact-$version.jar" }
    $folder=Join-Path $modules "$group/$artifact/$version"
    $item=Get-ChildItem -LiteralPath $folder -Recurse -File -Filter $File -ErrorAction SilentlyContinue | Select-Object -First 1
    if (!$item) { throw "本机缓存缺少 $Coordinate ($File)。请核对 GRADLE_USER_HOME 和 $folder" }
    $item.FullName
}

$homes=if ($JavaHome) { $JavaHome } else {
    $env:JAVA_HOME
    $javaCmd=Get-Command java -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($javaCmd) { Split-Path -Parent (Split-Path -Parent $javaCmd.Source) }
    if ($env:ProgramFiles) {
        Get-ChildItem -Path "$env:ProgramFiles/Eclipse Adoptium/jdk-25*" -Directory -ErrorAction SilentlyContinue | ForEach-Object FullName
    }
}
$jdk=$homes | Where-Object {
    $_ -and (Test-Path -LiteralPath "$_/release") -and
    (Select-String -Quiet -LiteralPath "$_/release" -Pattern '^JAVA_VERSION="25[."]')
} | Select-Object -First 1
if (!$jdk) { throw '需要 Java 25，可传入 -JavaHome 指定目录' }
$binary=if ($IsWindows) { 'bin/java.exe' } else { 'bin/java' }
$java=(Resolve-Path -LiteralPath (Join-Path $jdk $binary)).Path

$bundle=Join-Path $game 'minecraft-server.jar'
$server=Join-Path $game 'minecraft-extracted_server.jar'
foreach ($path in $bundle,$server) {
    if (!(Test-Path -LiteralPath $path -PathType Leaf)) { throw "本机 Loom 缓存缺少 $path。请核对 GRADLE_USER_HOME" }
}
$loader=Find-RslModule 'net.fabricmc:fabric-loader:0.20.1'
$installer=Read-RslJarEntry $loader 'fabric-installer.json' | ConvertFrom-Json
$libs=Read-RslJarEntry $bundle 'META-INF/libraries.list'
$classpath=@(
    $loader
    $server
    foreach ($dep in $installer.libraries.common + $installer.libraries.server) { Find-RslModule $dep.name }
    foreach ($line in ($libs.Trim() -split '\r?\n')) {
        $digest,$coordinate,$name=$line -split '\s+'
        Find-RslModule $coordinate ([IO.Path]::GetFileName($name))
    }
)
$probe=Get-ChildItem -LiteralPath "$root/mods" -Filter '*.jar' -File | Where-Object {
    (Read-RslJarEntry $_.FullName 'fabric.mod.json' | ConvertFrom-Json).id -eq 'rsl_probe'
} | Select-Object -First 1
if (!$probe) { throw "未找到带有 rsl_probe 的模组，请检查 $root/mods" }
$mods=@(
    $probe.FullName
    Find-RslModule 'net.fabricmc.fabric-api:fabric-api:0.170.0+26.4.1'
    Find-RslModule 'net.fabricmc.fabric-api:fabric-gametest-api-v1:4.0.56+d014d2f6ed'
)
if (!$PassThru) {
    Write-Output "Java 25  $java" "Minecraft 26.4.1  $server" "Fabric Loader 0.20.1  $loader" "Classpath  $($classpath.Count) jars"
    $mods
    return
}
[pscustomobject]@{
    Java=$java
    Server=$server
    Classpath=$classpath -join [IO.Path]::PathSeparator
    MainClass=$installer.mainClass.server
    Mods=$mods
}
