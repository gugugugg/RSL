#requires -Version 7.2
[CmdletBinding()]
param(
    [string]$Version='0.1.0',
    [string]$Destination,
    [string]$Portable,
    [switch]$Development,
    [switch]$PrototypeBase,
    [switch]$Archive
)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$build=if ($PrototypeBase) { 'v1.4-prototype' } else { 'v1.4-preview.1' }
if (!$Destination) { $Destination=Join-Path $root "dist/RSL-$Version-$build" }
$target=[IO.Path]::GetFullPath($Destination,(Get-Location).Path)
if ((Test-Path -LiteralPath $target) -or ($Archive -and (Test-Path -LiteralPath "$target.zip"))) { throw "输出目录或归档已存在，请指定新目录 $target" }
foreach($dir in 'tools/lib','mods','library/official','scripts','sdk/python','examples','docs','preview') {
    [IO.Directory]::CreateDirectory((Join-Path $target $dir))|Out-Null
}
foreach($module in 'rsl-core','rsl-compiler','rsl-sim','rsl-tools') {
    Copy-Item -LiteralPath "$root/$module/build/libs/$module-$Version.jar" -Destination "$target/tools/lib"
}
Copy-Item -Path "$root/rsl-tools/build/install/rsl/lib/gson-*.jar","$root/rsl-tools/build/install/rsl/lib/error_prone_annotations-*.jar" -Destination "$target/tools/lib"
Copy-Item -LiteralPath "$root/rsl-fabric/build/libs/rsl-fabric-$Version.jar" -Destination "$target/mods"
Copy-Item -LiteralPath "$root/rsl.bat" -Destination $target
foreach($script in 'Run-World.ps1','World-Trials.ps1','Start-Engine.ps1','Prepare-Engine.ps1','ReadCandidate.java','Test-Portable.ps1','Run-Calibration.ps1','verify_calibration.py') {
   Copy-Item -LiteralPath "$PSScriptRoot/$script" -Destination "$target/scripts"
}
[IO.File]::WriteAllText("$target/rsl",[IO.File]::ReadAllText("$root/scripts/rsl-unix.sh").Replace("`r`n","`n"),[Text.UTF8Encoding]::new($false))
$evidence=Join-Path $root 'evidence/phase8-v12'
if (!$Portable) { $Portable=Join-Path $evidence "portable" }
if (!$Development) {
    foreach($name in 'twin-fail','twin-pass') {
        $from="$Portable/$name"
        $file="$target/preview/$name.rsbp"
        Copy-Item -LiteralPath "$from/candidate.rsbp" -Destination $file
        [IO.Directory]::CreateDirectory("$file.files") | Out-Null
        foreach($part in 'report.json','observations.json','scenario.json','acceptance.json','profile.json','installation.json','history.rsev') {
            Copy-Item -LiteralPath "$from/$part" -Destination "$file.files"
        }
    }
    Copy-Item -LiteralPath "$Portable/twin-pass.rsproj" -Destination "$target/examples"
}
Copy-Item -LiteralPath "$root/sdk/python/rsl.py","$root/sdk/python/verify_a02.py" -Destination "$target/sdk/python"
Copy-Item -LiteralPath "$root/library/official/rsl" -Recurse -Destination "$target/library/official"
foreach($example in Get-ChildItem -LiteralPath "$root/examples" -Directory) {
    if (!(Test-Path -LiteralPath "$($example.FullName)/rsl.toml")) { continue }
    $where=[IO.Directory]::CreateDirectory((Join-Path "$target/examples" $example.Name))
    foreach($name in 'src','lib','tests','profiles','rsl.toml','rsl.lock','placement.json','group.json','README.md') {
        $path=Join-Path $example.FullName $name
        if (Test-Path -LiteralPath $path) { Copy-Item -LiteralPath $path -Recurse -Destination $where.FullName }
    }
    $releaseProfile="$evidence/space/catalog/profile.json"
    if ((Test-Path -LiteralPath $releaseProfile) -and (Test-Path -LiteralPath "$where/profiles/lab-fabric.json")) {
        Copy-Item -LiteralPath $releaseProfile -Destination "$where/profiles/lab-fabric.json" -Force
    }
}
if(Test-Path -LiteralPath "$PSScriptRoot/engine/Resolve-Engine.ps1"){
    Copy-Item -LiteralPath "$PSScriptRoot/engine" -Recurse -Destination "$target/scripts"
}
if (!$PrototypeBase) {
    $examples = [ordered]@{
        'logic-lab'='evidence/prototype-v14/logic'
        'r16'='evidence/wide-v14/r16'
        'wires'='evidence/wide-v14/wires'
        'ironworks'='六台机器/U2-超高速刷铁机'
    }
    foreach ($name in $examples.Keys) {
        $dest = Join-Path $target "examples/$name"
        [IO.Directory]::CreateDirectory($dest) | Out-Null
        foreach ($part in 'src','rsl.toml','rsl.lock') {
            Copy-Item -LiteralPath "$root/$($examples[$name])/$part" -Recurse -Destination $dest
        }
        $profile = Join-Path $root "$($examples[$name])/profiles"
        if (!(Test-Path -LiteralPath $profile)) { $profile = Join-Path $target 'examples/twin/profiles' }
        Copy-Item -LiteralPath $profile -Recurse -Destination $dest
    }
    $proof = Join-Path $root 'evidence/wide-v14'
    foreach ($part in 'README.md','verify.py','native.py','observe.py') {
        Copy-Item -LiteralPath "$proof/r16/$part" -Destination "$target/examples/r16"
    }
    [IO.Directory]::CreateDirectory("$target/examples/r16/challenges") | Out-Null
    Copy-Item -LiteralPath "$proof/blind/Blind.rsl" -Destination "$target/examples/r16/challenges"
    Copy-Item -LiteralPath "$proof/variants/Exchange.rsl","$proof/variants/Palette.rsl","$proof/startup.rsl" -Destination "$target/examples/logic-lab/src"
}
foreach($doc in @(Get-ChildItem -LiteralPath "$root/docs" -File | Where-Object { $_.Extension -eq '.md' -or $_.Name -eq 'Apache-2.0.txt' } | Sort-Object Name | ForEach-Object Name)) {
    $content=Get-Content -LiteralPath "$root/docs/$doc" -Raw -Encoding utf8
    $content=$content.Replace('../evidence/wide-v14/r16/','../examples/r16/').Replace('../evidence/prototype-v14/logic/src/','../examples/logic-lab/src/')
    $content=$content.Replace('[隔离世界验收记录](../evidence/06/build/README.md) ','源码工程的隔离世界验收记录')
    $content=$content -replace '\[([^\]]+)\]\(\.\./(evidence/[^)]+)\)','$1（源码目录 `$2`）'
    Set-Content -LiteralPath "$target/docs/$doc" -Value $content -NoNewline -Encoding utf8
}
if (Test-Path -LiteralPath "$root/docs/guide.md") {
    $guide=Get-Content -LiteralPath "$root/docs/guide.md" -Raw -Encoding utf8
    $guide = $guide.Replace('](../examples/','](examples/').Replace('../evidence/wide-v14/r16/','examples/r16/')
    ($guide -replace '\]\(([A-Za-z0-9_-]+\.md)\)','](docs/$1)') |Set-Content -Encoding utf8 -LiteralPath "$target/README.md"
}
$files=Get-ChildItem -LiteralPath $target -Recurse -File
[ordered]@{version=$Version; build=$build; semanticRevision='rsl-1.0-draft.4'; supportedSemanticRevisions=@('rsl-1.0-draft.2','rsl-1.0-draft.3','rsl-1.0-draft.4'); minecraft='26.4.1'; files=@($files|Sort-Object FullName|ForEach-Object {
    [ordered]@{name=[IO.Path]::GetRelativePath($target,$_.FullName).Replace('\','/');bytes=$_.Length}
})} |ConvertTo-Json -Depth 4|Set-Content -Encoding utf8 -LiteralPath "$target/manifest.json"
if($Archive) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [IO.Compression.ZipFile]::CreateFromDirectory($target,"$target.zip",[IO.Compression.CompressionLevel]::Optimal,$true)
    $zip=[IO.Compression.ZipFile]::OpenRead("$target.zip")
    try {
        $actual=@($zip.Entries|Where-Object { $_.Name })
        if ($actual.Count -ne ($files.Count+1)) { throw '压缩包文件数不同' }
        foreach($entry in $actual) {
            $local=Join-Path $target $entry.FullName.Substring($entry.FullName.IndexOf('/')+1)
            $data=[IO.MemoryStream]::new()
            $reader=$entry.Open()
            try { $reader.CopyTo($data) } finally { $reader.Dispose() }
            if (![System.Linq.Enumerable]::SequenceEqual([byte[]]$data.ToArray(),[byte[]][IO.File]::ReadAllBytes($local))) {
                throw "回读不一致 $local"
            }
            $data.Dispose()
        }
    } finally { $zip.Dispose() }
}
Write-Host "$target ($($files.Count+1) files)"
