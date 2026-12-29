#requires -Version 7.2
param(
    [Parameter(Mandatory)][string]$Results,
    [Parameter(Mandatory)][string]$Destination
)
$ErrorActionPreference = 'Stop'
$Results = (Resolve-Path -LiteralPath $Results).Path
function Read-RslJson([string]$Relative) {
    Get-Content -LiteralPath "$Results/$Relative" -Raw -Encoding utf8 | ConvertFrom-Json
}
function Read-RslRows([string]$Relative) {
    Import-Csv -LiteralPath "$Results/$Relative" -Delimiter ([char]9) -Encoding utf8
}
$verified = Read-RslJson 'verification.json'
if ($verified.result -ne 'PASS') { throw '复核未完成，无法生成实测图表。' }
$payload = [ordered]@{
    verification = $verified
    time = (Read-RslRows 'benchmark/machine.tsv' | Where-Object key -eq 'startedUtc').value
    states = @{}
    events = @{}
    routes = @{}
    sections = @{}
    seeds = @{}
}
foreach ($name in 'baseline','resume','branch','swap') {
    $payload.states[$name] = @(Read-RslRows "$name/states.tsv")
    $payload.events[$name] = @(Read-RslRows "$name/events.rsev")
}
foreach ($name in 'crossing','array16','array16-repaired','alternate16','alternate16-repaired','array64','array256') {
    $route = Read-RslJson "$name/summary.json"
    $payload.routes[$name] = $route | Select-Object -Property * -ExcludeProperty cases
    if ($route.ports -ne 16) { continue }
    $net = if ($name.StartsWith('alternate')) { 'X4' } else { 'X0' }
    $payload.sections[$name] = @(Read-RslRows "$name/interference-wave.tsv" |
        Where-Object { $_.scene -eq 'interference' -and $_.case -eq 'all-low' -and $_.phase -eq 'post' -and
                        $_.gt -eq '0' -and $_.net -eq $net -and [int]$_.x -le 12 } |
        Sort-Object { [int]$_.x } | Select-Object x,y,z,power)
}
foreach ($dir in Get-ChildItem -LiteralPath "$Results/spawn" -Directory) {
    $seed = $dir.Name.Substring(5)
    $payload.seeds[$seed] = @{}
    foreach ($arm in 'REAL','VIRTUAL','LOADED_ONLY') {
        $path = "spawn/$($dir.Name)/$arm"
        $payload.seeds[$seed][$arm] = @{
            slimes = @(Read-RslRows "$path/natural.tsv" | Where-Object entity -eq 'minecraft:slime' | Select-Object gt,chunkX,chunkZ)
            chunks = @(Read-RslRows "$path/chunks.tsv" | Where-Object slimeChunk -eq 'true' | Select-Object chunkX,chunkZ)
        }
    }
}
$json = ($payload | ConvertTo-Json -Depth 16 -Compress -EscapeHandling EscapeHtml)
$template = Get-Content -LiteralPath "$PSScriptRoot/prototype-report.html" -Raw -Encoding utf8
[IO.File]::WriteAllText([IO.Path]::GetFullPath($Destination), $template.Replace('/*RSL_DATA*/', $json))

