param([string]$Java, [string]$ClassPath, [string]$OutDir, [string]$ModelRoot)
$ErrorActionPreference = 'Stop'
$ollama = (Get-Command ollama).Source
$models = (Resolve-Path -LiteralPath $ModelRoot).Path
if (-not (Test-Path -LiteralPath "$models/manifests/registry.ollama.ai/library/nomic-embed-text/latest")) {
    throw 'Specify -ModelRoot with an installed nomic-embed-text:latest'
}
$homeDir = (New-Item -Path (Join-Path (Split-Path -Parent $OutDir) 'server-home') -ItemType Directory).FullName
$listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback,0)
$listener.Start()
$port = $listener.LocalEndpoint.Port
$listener.Stop()
$previousPort = $env:RSL_EMBED_PORT
$rows = @()
function Invoke-LibraryLookup([string]$Query, [switch]$Semantic) {
    $options = @('--kind','component','--project','examples/twin','--tier','official','--json')
    if ($Semantic) { $options += '--semantic' }
    $json = & $Java '-Dstdout.encoding=UTF-8' -cp $ClassPath dev.rsl.tools.Main search $Query @options
    if ($LASTEXITCODE) { throw "CLI ranking failed. $json" }
    return $json | ConvertFrom-Json -AsHashtable
}
try {
    $env:RSL_EMBED_PORT = "$port"
    $server = Start-Process -FilePath $ollama -ArgumentList 'serve' -WindowStyle Hidden -PassThru -WorkingDirectory $homeDir -Environment @{
        OLLAMA_HOST="127.0.0.1:$port"; OLLAMA_MODELS=$models; OLLAMA_NO_CLOUD='1'; OLLAMA_NOPRUNE='1'
        USERPROFILE=$homeDir; HOME=$homeDir; TEMP=$homeDir; TMP=$homeDir
        CUDA_VISIBLE_DEVICES='-1'; GGML_VK_VISIBLE_DEVICES='-1'; ROCR_VISIBLE_DEVICES='-1'
    } -RedirectStandardError "$homeDir/ollama.log" -RedirectStandardOutput "$homeDir/out.log"
    try {
        while (-not $server.HasExited) {
            if (Select-String -LiteralPath "$homeDir/ollama.log" -SimpleMatch "Listening on 127.0.0.1:$port" -Quiet) { break }
            Start-Sleep -Milliseconds 200
        }
        if ($server.HasExited) { throw "Isolated Ollama failed. See $homeDir/ollama.log" }
        $version = (Invoke-RestMethod -Uri "http://127.0.0.1:$port/api/version" -NoProxy).version
        $queries = [ordered]@{
            'sum two binary digits'='std.logic.HalfAdder'
            'separate mixed goods into different bins'='std.sorting.SlimeSorter'
            '按物品种类分拣'='std.sorting.SlimeSorter'
        }
        $components = (Invoke-LibraryLookup '').results.Count
        foreach ($q in $queries.Keys) {
            $off = Invoke-LibraryLookup $q
            $on = Invoke-LibraryLookup $q -Semantic
            if ($on.ranking.mode -ne 'local-embedding' -or $on.ranking.scored -ne $components -or
                $on.results[0].id -ne $queries[$q]) { throw "Unexpected semantic ranking for $q" }
            $rows += [ordered]@{
                query=$q; lexical=@($off.results | ForEach-Object { $_.id })
                ranking=$on.ranking; top3=@($on.results | Select-Object -First 3 -Property id,score)
            }
        }
    }
    finally {
        if (-not $server.HasExited) { $server.Kill($true); $server.WaitForExit() }
    }
    $requests = @(Select-String -LiteralPath "$homeDir/out.log" -Pattern 'POST\s+"/api/embed"').Count
    if ($requests -ne $rows.Count) { throw "Expected one embedding batch per opt-in lookup, got $requests" }
    $fallback = Invoke-LibraryLookup '半加器' -Semantic
    if ($fallback.ranking.reason -ne 'LOCAL_EMBEDDING_UNAVAILABLE' -or $fallback.results[0].id -ne 'std.logic.HalfAdder') {
        throw 'Unavailable service did not fall back to lexical search'
    }
    [ordered]@{
        status='PASS'; ollama=$version; host='127.0.0.1'; cloudDisabled=$true; kind='component'
        eligible=$components; embeddingRequests=$requests; queries=$rows; serverExited=$server.HasExited
        offlineFallback=$fallback.ranking; offlineFirst=$fallback.results[0].id
    } | ConvertTo-Json -Depth 9 | Set-Content -LiteralPath "$OutDir/semantic.json" -Encoding utf8NoBOM
    Write-Output "Local ranking PASS. $OutDir/semantic.json"
}
finally {
    $env:RSL_EMBED_PORT = $previousPort
    foreach ($file in 'id_ed25519','id_ed25519.pub') {
        $identity = Join-Path $homeDir ".ollama/$file"
        if (Test-Path -LiteralPath $identity) { Remove-Item -LiteralPath $identity }
    }
}
