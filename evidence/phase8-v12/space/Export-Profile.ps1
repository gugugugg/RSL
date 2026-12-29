#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Kit,
    [Parameter(Mandatory)][string]$Results,
    [string]$Id = ('profile-' + [guid]::NewGuid().ToString('N')),
    [string]$JavaHome
)

$ErrorActionPreference = 'Stop'
$launcher = (Resolve-Path -LiteralPath (Join-Path $Kit 'scripts/Start-Engine.ps1')).Path
$folder = [IO.Path]::GetFullPath($Results,(Get-Location).Path)
$settings = @{ Mode='profile'; Id=$Id; Results=$folder; Offline=$true }
if ($JavaHome) { $settings.JavaHome=$JavaHome }
& $launcher @settings
$file = Join-Path $folder "$Id/profile.json"
$profile = Get-Content -LiteralPath $file -Raw -Encoding utf8 | ConvertFrom-Json -AsHashtable -Depth 100
$shapes = $profile.catalog.entityShapes
$cart = $shapes['minecraft:hopper_minecart']
$item = $shapes['minecraft:item']
if ($cart.width -le 0 -or $cart.height -le 0 -or $item.width -le 0 -or $item.height -le 0) {
    throw "导出的档案缺少实际矿车或掉落物形状，检查模组包是否更新。$file"
}
if (-not $profile.catalog.ContainsKey('randomTickBlocks')) { throw "档案缺少随机刻能力清单。$file" }
$summary = [ordered]@{
    profileId=$profile.profileId
    minecraft=$profile.catalog.minecraft
    entityShapes=$shapes.Count
    randomTickBlocks=$profile.catalog.randomTickBlocks.Count
    cart=$cart
    item=$item
}
$summary | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath (Join-Path $folder "$Id/shapes.json") -Encoding utf8
$summary
Write-Output $file
