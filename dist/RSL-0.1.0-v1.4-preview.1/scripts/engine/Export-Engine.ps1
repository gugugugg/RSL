#requires -Version 7.2
[CmdletBinding(DefaultParameterSetName='Cache')]
param(
    [Parameter(Mandatory)][string]$Destination,
    [Parameter(ParameterSetName='Cache')][string]$GradleHome = $env:GRADLE_USER_HOME,
    [Parameter(ParameterSetName='Cache')][string]$JavaHome,
    [Parameter(ParameterSetName='Server', Mandatory)][string]$ServerJar,
    [Parameter(ParameterSetName='Server')][string]$FabricHome,
    [string]$ReleaseRoot = (Join-Path $PSScriptRoot '../..')
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Engine-Files.ps1"
$target = Get-RslLocalPath $Destination
$release = Get-RslLocalPath $ReleaseRoot
if ((Test-Path -LiteralPath $target) -and
    (![IO.Directory]::Exists($target) -or (Get-ChildItem -LiteralPath $target -Force | Select-Object -First 1))) {
    throw "目标应为空目录或新目录，已有内容未修改 $target"
}
if ((Test-Path -LiteralPath "$release/manifest.json") -and
    ![IO.Path]::GetRelativePath($release,$target).StartsWith("..$([IO.Path]::DirectorySeparatorChar)") -and
    [IO.Path]::GetPathRoot($release) -eq [IO.Path]::GetPathRoot($target)) {
    throw '请将本机依赖保存到发行目录之外。'
}

function Find-RslFabricFiles([string]$Folder) {
    $files = @{}
    $required = $catalog.loader + $catalog.fabricLibraries + $catalog.mods
    $dirs = @($Folder, "$Folder/libraries", "$Folder/.fabric/libraries", "$Folder/mods")
    foreach ($dir in $dirs) {
        if (![IO.Directory]::Exists($dir)) { continue }
        foreach ($jar in Get-ChildItem -LiteralPath $dir -File -Filter '*.jar' -Recurse:($dir -ne $Folder)) {
            if ($jar.Name -in $required.file -and !$files.ContainsKey($jar.Name)) { $files[$jar.Name] = $jar.FullName }
        }
    }
    $missing = @($required.file | Where-Object { !$files.ContainsKey($_) })
    if ($missing.Count) { throw "请在 $Folder 提供本机已有的依赖 $($missing -join ', ')" }
    foreach ($spec in $required) { Confirm-RslJar $files[$spec.file] $spec }
    return $files
}

function Find-RslCachedFiles {
    $script = Join-Path $release 'scripts/Prepare-Engine.ps1'
    $params = @{ PassThru = $true; JavaHome = $JavaHome; GradleHome = $GradleHome }
    # 0.1.0 previews predate the engine override. Newer builds must ignore the active local engine here.
    if ((Get-Command -Name $script).Parameters.ContainsKey('EngineHome')) { $params.EngineHome = '' }
    $resolved = & $script @params
    $files = @{}
    foreach ($path in $resolved.Classpath.Split([IO.Path]::PathSeparator) + $resolved.Mods) {
        $file = [IO.Path]::GetFileName($path)
        if ($file -in $allFiles.file) { $files[$file] = $path }
    }
    foreach ($spec in $allFiles) {
        if (!$files.ContainsKey($spec.file)) { throw "缓存清单缺少 $($spec.file)" }
        Confirm-RslJar $files[$spec.file] $spec
    }
    return $files
}

$bundle = $null
$embedded = @{}
try {
    if ($PSCmdlet.ParameterSetName -eq 'Server') {
        $jar = Get-RslLocalPath $ServerJar
        $fabric = if ($FabricHome) { Get-RslLocalPath $FabricHome } else { Split-Path -Parent $jar }
        $files = Find-RslFabricFiles $fabric
        $bundle = [IO.Compression.ZipFile]::OpenRead($jar)
        $serverEntry = "META-INF/versions/$($catalog.minecraft)/server-$($catalog.minecraft).jar"
        $embedded[$catalog.server[0].file] = $bundle.GetEntry($serverEntry)
        if (!$embedded[$catalog.server[0].file]) { throw "需要原版 Minecraft $($catalog.minecraft) 完整服务端包，缺少 $serverEntry" }
        foreach ($entry in $bundle.Entries) {
            if ($entry.FullName.StartsWith('META-INF/libraries/') -and $entry.Name -in $catalog.gameLibraries.file) {
                $embedded[$entry.Name] = $entry
            }
        }
        foreach ($spec in $catalog.server + $catalog.gameLibraries) {
            if ($embedded[$spec.file].Length -ne $spec.bytes) { throw "服务端内缺失或版本不符 $($spec.file)" }
        }
    } else { $files = Find-RslCachedFiles }
    [IO.Directory]::CreateDirectory($target) | Out-Null
    foreach ($spec in $allFiles) {
        $path = Join-Path $target $spec.file
        if ($embedded.ContainsKey($spec.file)) {
            [IO.Compression.ZipFileExtensions]::ExtractToFile($embedded[$spec.file], $path, $false)
        } else { [IO.File]::Copy($files[$spec.file],$path,$false) }
        Confirm-RslJar $path $spec
    }
    [IO.File]::Copy($catalogPath, (Join-Path $target 'engine.json'), $false)
} finally {
    if ($bundle) { $bundle.Dispose() }
}
Write-Output "Minecraft $($catalog.minecraft)，已保存 $($allFiles.Count) 个本地依赖文件至 $target"
