#requires -Version 7.2
# The release defines the ordered classpath. Never discover extra jars from an engine directory.
$catalogPath = Join-Path $PSScriptRoot 'engine-26.4.1.json'
$catalog = Get-Content -LiteralPath $catalogPath -Raw -Encoding utf8 | ConvertFrom-Json
$classFiles = $catalog.loader + $catalog.server + $catalog.fabricLibraries + $catalog.gameLibraries
$allFiles = $classFiles + $catalog.mods

function Get-RslLocalPath([string]$Path) {
    $full = [IO.Path]::GetFullPath($Path, (Get-Location).Path)
    if ($IsWindows -and $full.StartsWith('\\')) { throw "请使用本机目录 $Path" }
    return $full
}

function Confirm-RslJar([string]$File, $Spec) {
    if (![IO.File]::Exists($File)) { throw "本地引擎缺少 $File" }
    if ([IO.FileInfo]::new($File).Length -ne $Spec.bytes) {
        throw "文件大小与 Minecraft $($catalog.minecraft) 配套版本不符 $File"
    }
}

function Read-RslEngineEntry([string]$File, [string]$Name) {
    $archive = [IO.Compression.ZipFile]::OpenRead($File)
    try {
        $entry = $archive.GetEntry($Name)
        if (!$entry) { return }
        $reader = [IO.StreamReader]::new($entry.Open())
        try { $reader.ReadToEnd() } finally { $reader.Dispose() }
    } finally { $archive.Dispose() }
}

function Get-RslEngineJava([string]$HomeDir) {
    $homes = if ($HomeDir) { $HomeDir } else {
        $env:JAVA_HOME
        $command = Get-Command java -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($command) { Split-Path -Parent (Split-Path -Parent $command.Source) }
        if ($env:ProgramFiles) {
            Get-ChildItem -Path "$env:ProgramFiles/Eclipse Adoptium/jdk-25*" -Directory -ErrorAction SilentlyContinue |
                ForEach-Object FullName
        }
    }
    $binary = if ($IsWindows) { 'bin/java.exe' } else { 'bin/java' }
    foreach ($dir in $homes) {
        if ($dir -and (Test-Path -LiteralPath "$dir/$binary" -PathType Leaf) -and
            (Test-Path -LiteralPath "$dir/release" -PathType Leaf) -and
            (Select-String -Quiet -LiteralPath "$dir/release" -Pattern '^JAVA_VERSION="25[."]')) {
            return (Resolve-Path -LiteralPath "$dir/$binary").Path
        }
    }
    throw '需要本机 Java 25。可用 -JavaHome 指定含 bin 和 release 的目录。'
}
