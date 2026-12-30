#requires -Version 7.2
[CmdletBinding()]
param([string]$Destination, [switch]$Archive, [switch]$SkipBuild)
$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
if (!$Destination) { $Destination = Join-Path $root 'dist/RSL-0.1.0-v1.4-prototype' }
$target = [IO.Path]::GetFullPath($Destination, (Get-Location).Path)
if ((Test-Path -LiteralPath $target) -or ($Archive -and (Test-Path -LiteralPath "$target.zip"))) {
    throw "请指定新的输出目录 $target"
}
if (!$SkipBuild) {
    Push-Location -LiteralPath $root
    try {
        & "$root/gradlew.bat" --offline --console=plain build :rsl-tools:installDist
        if ($LASTEXITCODE) { throw 'RSL 构建失败' }
    } finally { Pop-Location }
}
& "$root/scripts/New-Distribution.ps1" -Destination $target -PrototypeBase
$example = Join-Path $target 'examples/logic-lab'
[IO.Directory]::CreateDirectory($example) | Out-Null
foreach ($part in 'rsl.toml','rsl.lock','src') {
    Copy-Item -LiteralPath "$PSScriptRoot/logic/$part" -Recurse -Destination $example
}
Copy-Item -LiteralPath "$target/examples/twin/profiles" -Recurse -Destination $example
$intro = [IO.File]::ReadAllText("$PSScriptRoot/quickstart.md").Replace('(logic/src/', '(examples/logic-lab/src/')
$guide = [IO.File]::ReadAllText("$target/README.md").Replace('本包构建为 `v1.3`。','以下为 v1.3 示例。')
[IO.File]::WriteAllText("$target/README.md", $intro + "`n`n---`n`n" + $guide, [Text.UTF8Encoding]::new($false))

$manifest = Get-Content "$target/manifest.json" -Encoding utf8 -Raw | ConvertFrom-Json
$manifest.build = 'v1.4-prototype'
$manifest.semanticRevision = 'rsl-1.0-draft.4'
$manifest.supportedSemanticRevisions = @('rsl-1.0-draft.2','rsl-1.0-draft.3','rsl-1.0-draft.4')
$manifest.files = @(Get-ChildItem -LiteralPath $target -Recurse -File | Sort-Object FullName | ForEach-Object {
    $name = [IO.Path]::GetRelativePath($target,$_.FullName).Replace('\','/')
    if ($name -ne 'manifest.json') { [ordered]@{name=$name; bytes=$_.Length} }
})
$manifest | ConvertTo-Json -Depth 5 | Set-Content -Encoding utf8 -LiteralPath "$target/manifest.json"
if ($Archive) {
    [IO.Compression.ZipFile]::CreateFromDirectory($target,"$target.zip",[IO.Compression.CompressionLevel]::Optimal,$true)
    $zip = [IO.Compression.ZipFile]::OpenRead("$target.zip")
    try {
        $entries = @($zip.Entries | Where-Object { $_.Name })
        if ($entries.Count -ne $manifest.files.Count+1) { throw '原型包文件数量不符' }
        foreach ($entry in $entries) {
            $local = Join-Path $target $entry.FullName.Substring($entry.FullName.IndexOf('/')+1)
            $stream = $entry.Open()
            $data = [IO.MemoryStream]::new()
            try {
                $stream.CopyTo($data)
                if (![System.Linq.Enumerable]::SequenceEqual([byte[]]$data.ToArray(),[byte[]][IO.File]::ReadAllBytes($local))) {
                    throw "回读不一致 $local"
                }
            } finally {
                $data.Dispose()
                $stream.Dispose()
            }
        }
    } finally { $zip.Dispose() }
}
Write-Host "RSL v1.4 prototype  $target  $($manifest.files.Count+1) files"
