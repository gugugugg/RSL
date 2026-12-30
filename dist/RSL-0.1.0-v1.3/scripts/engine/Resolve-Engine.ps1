#requires -Version 7.2
[CmdletBinding()]
param(
    [string]$EngineHome = $env:RSL_ENGINE_HOME,
    [string]$JavaHome,
    [string]$ReleaseRoot = (Join-Path $PSScriptRoot '../..')
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Engine-Files.ps1"
if (!$EngineHome) { throw '请传入 -EngineHome 或设置 RSL_ENGINE_HOME。' }
$engine = Get-RslLocalPath $EngineHome
$release = Get-RslLocalPath $ReleaseRoot
if (![IO.File]::Exists("$engine/engine.json")) { throw "缺少 $engine/engine.json，请用 Export-Engine.ps1 准备引擎。" }
$local = Get-Content -LiteralPath "$engine/engine.json" -Raw -Encoding utf8 | ConvertFrom-Json
if ($local.minecraft -ne $catalog.minecraft -or $local.mainClass -ne $catalog.mainClass) {
    throw "本地引擎的依赖清单与当前版本不符，请按 $catalogPath 重新准备。"
}
$java = Get-RslEngineJava $JavaHome
foreach ($spec in $allFiles) { Confirm-RslJar (Join-Path $engine $spec.file) $spec }
$probe = @(foreach ($jar in Get-ChildItem -LiteralPath "$release/mods" -Filter '*.jar' -File) {
    $mod = Read-RslEngineEntry $jar.FullName 'fabric.mod.json' | ConvertFrom-Json
    if ($mod.id -eq 'rsl_probe') { $jar.FullName }
})
if ($probe.Count -ne 1) { throw "请在 $release/mods 中保留一个 rsl_probe 模组，当前有 $($probe.Count) 个。" }
$classpath = @(foreach ($spec in $classFiles) { Join-Path $engine $spec.file })
$mods = @($probe[0]; foreach ($spec in $catalog.mods) { Join-Path $engine $spec.file })
if ($env:RSL_ENGINE_MODS) {
    foreach ($file in $env:RSL_ENGINE_MODS.Split([IO.Path]::PathSeparator)) {
        if ([string]::IsNullOrWhiteSpace($file)) { continue }
        if (![IO.Path]::IsPathFullyQualified($file) -or ![IO.File]::Exists($file)) { throw "找不到指定的本地 Fabric 模组 $file" }
        $mods += $file
    }
}
[pscustomobject]@{
    Java      = $java
    Server    = Join-Path $engine $catalog.server[0].file
    Classpath = $classpath -join [IO.Path]::PathSeparator
    MainClass = $catalog.mainClass
    Mods      = $mods
}
