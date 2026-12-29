# Each row receives the unchanged scenario and candidate in an independent native server.
function Invoke-RslTrialWorlds {
    [CmdletBinding()]param(
        [string]$Root,[string]$Launcher,[string]$Dest,[string]$InputRef,
        [string]$Id,[string]$Mode,[string]$JavaHome,[string]$World,
        [switch]$Offline,[switch]$Client,[int]$Window
    )
    if ($Client -or $Mode -notin 'execute','batch' -or $null -ne $env:RSL_TRIAL_INDEX) { return $false }
    $scenario=Join-Path $InputRef 'scenario.json'
    if (!(Test-Path -LiteralPath $scenario)) { return $false }
    $plan=Get-Content -LiteralPath $scenario -Raw -Encoding utf8 | ConvertFrom-Json -AsHashtable -Depth 100
    if ($plan.trials.Count -lt 2) { return $false }
    if ([IO.Path]::GetFileName($Id) -ne $Id -or $Id -in '.','..') { throw '运行号不能是路径' }
    $out=Join-Path $Dest $Id
    if (Test-Path -LiteralPath "$out/execution.json") { throw "已有此运行号 $out" }
    [IO.Directory]::CreateDirectory($out) | Out-Null
    $folders=[Collections.Generic.List[string]]::new()
    $tests=[xml]'<testsuite/>'
    $advanced=[long]0
    $used=[Collections.Generic.List[object]]::new()
    $saved=$env:RSL_TRIAL_INDEX
    try {
        for ($index=0; $index -lt $plan.trials.Count; $index++) {
            $env:RSL_TRIAL_INDEX=[string]$index
            $run=Join-Path $out "trials/$index"
            $child=Join-Path $run $Id
            $folders.Add($child)
            $launch=@{ Results=$run; Mode=$Mode; Id=$Id; InputPath=$InputRef; Offline=$Offline; JavaHome=$JavaHome }
            if($Window){$launch.Window=$Window}
            if($World){$launch.World=$World}
            try {
                & $Launcher @launch | Out-Host
            } finally {
                foreach($file in 'native-started.json','profile-check.json','active-profile.json','world.json','site.json') {
                    $path=Join-Path $child $file
                    if ((Test-Path -LiteralPath $path) -and !(Test-Path -LiteralPath "$out/$file")) {
                        Copy-Item -LiteralPath $path -Destination "$out/$file"
                    }
                }
                if (Test-Path -LiteralPath "$child/tick-usage.json") {
                    $account=Get-Content -LiteralPath "$child/tick-usage.json" -Raw | ConvertFrom-Json -AsHashtable
                    $advanced+=$account.advancedGt
                    foreach($usage in $account.tickUsage){$used.Add($usage)}
                    $account.advancedGt=$advanced
                    $account.tickUsage=$used
                    $account | ConvertTo-Json -Depth 12 | Set-Content -LiteralPath "$out/tick-usage.json" -Encoding utf8NoBOM
                }
            }
            [xml]$result=Get-Content -LiteralPath "$child/gametest.xml" -Raw
            $null=$tests.DocumentElement.AppendChild($tests.ImportNode($result.DocumentElement,$true))
        }
        $tests.Save("$out/gametest.xml")
        $java=if($JavaHome){Join-Path $JavaHome 'bin/java.exe'}elseif($env:JAVA_HOME){Join-Path $env:JAVA_HOME 'bin/java.exe'}else{'java'}
        $libraries=@("$Root/rsl-core/build/classes/java/main","$Root/tools/lib/*","$Root/rsl-tools/build/install/rsl/lib/*")
        & $java '-Dfile.encoding=UTF-8' -cp ($libraries -join [IO.Path]::PathSeparator) dev.rsl.core.TrialArchive $out @folders | Out-Host
        if ($LASTEXITCODE) { throw "无法合并试次 $out" }
        Write-Host $out
        return $true
    } finally { $env:RSL_TRIAL_INDEX=$saved }
}
