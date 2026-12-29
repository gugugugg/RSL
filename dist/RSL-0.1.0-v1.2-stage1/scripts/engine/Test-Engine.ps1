#requires -Version 7.2
[CmdletBinding()]
param(
    [string]$EngineHome = $env:RSL_ENGINE_HOME,
    [string]$JavaHome,
    [string]$ReleaseRoot = (Join-Path $PSScriptRoot '../..')
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Engine-Files.ps1"
$engine = & "$PSScriptRoot/Resolve-Engine.ps1" -EngineHome $EngineHome -JavaHome $JavaHome -ReleaseRoot $ReleaseRoot
$cp = $engine.Classpath.Split([IO.Path]::PathSeparator)
foreach ($path in $cp + $engine.Mods) {
    $zip = [IO.Compression.ZipFile]::OpenRead($path)
    try {
        if (!$zip.Entries.Count) { throw "空的 JAR 文件 $path" }
        if ($path -eq $engine.Server -and !$zip.GetEntry('net/minecraft/server/Main.class')) {
            throw "服务端入口缺失 $path"
        }
    } finally { $zip.Dispose() }
}
$game = Read-RslEngineEntry $engine.Server 'version.json' | ConvertFrom-Json
if ($game.id -ne $catalog.minecraft) { throw "服务端版本不符 $($game.id)" }
$installer = Read-RslEngineEntry $cp[0] 'fabric-installer.json' | ConvertFrom-Json
if ($installer.mainClass.server -ne $engine.MainClass) { throw "Fabric Loader 服务端入口不符 $($cp[0])" }
foreach ($path in @($cp[0]) + $engine.Mods) {
    $mod = Read-RslEngineEntry $path 'fabric.mod.json' | ConvertFrom-Json
    if (!$mod.id) { throw "模组描述缺失 $path" }
    Write-Output "$($mod.id) $($mod.version)"
}
Write-Output "PASS  Minecraft $($game.id)  $($cp.Count) classpath jars  Java 25 $($engine.Java)"
