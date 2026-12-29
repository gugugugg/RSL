$ErrorActionPreference='Stop'
$env:RSL_STATE_HOME=Join-Path $PSScriptRoot 'state'
Set-Location -LiteralPath (Join-Path $PSScriptRoot 'kit')
$workspace = Join-Path (Get-Location) ("work/retake-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $workspace | Out-Null
$project = Join-Path $workspace "project"
Copy-Item -LiteralPath "examples/retake" -Destination $project -Recurse
$group = Join-Path $project "group.json"
$one = .\rsl.bat compile --project $project --test field.delay.Arrival --json | ConvertFrom-Json
Write-Host "Step 1, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 1"}
$frozen = .\rsl.bat freeze --project $project --blueprint $one.candidateId --revision $one.revision --group "@$group" --json | ConvertFrom-Json
Write-Host "Step 2, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 2"}
$frozen | Select-Object specId, revision, rule
$frozen.members[0].scenario.dependencies.requiredDefinitions
$base = .\rsl.bat test --project $project --blueprint $one.candidateId --spec $frozen.specId --offline --json | ConvertFrom-Json
Write-Host "Step 3, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 3"}
$src = Join-Path $project "src/rack.rsl"
$text = Get-Content -LiteralPath $src -Raw -Encoding utf8
$text.Replace("return 6gt", "return 8gt") | Set-Content -LiteralPath $src -Encoding utf8NoBOM -NoNewline
$two = .\rsl.bat compile --project $project --test field.delay.Arrival --json | ConvertFrom-Json
Write-Host "Step 4, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 4"}
$oldSpec = .\rsl.bat test --project $project --blueprint $two.candidateId --spec $frozen.specId --offline --json | ConvertFrom-Json
Write-Host "Step 5, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 5"}
$member = $base.members[1].runId
$oldRun = .\rsl.bat test --project $project --blueprint $two.candidateId --spec-from-run $member --offline --json | ConvertFrom-Json
Write-Host "Step 6, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 6"}
$fresh = .\rsl.bat test --project $project --blueprint $two.candidateId --revision $two.revision --group "@$group" --offline --json | ConvertFrom-Json
Write-Host "Step 7, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 1) {throw "Unexpected exit at 7"}
$base,$oldSpec,$oldRun,$fresh | Select-Object status,specId,runId
$fresh.members[0].checks[0].edge
.\rsl.bat spec --spec-from-run $member --project $project --json
Write-Host "Step 8, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 8"}
.\rsl.bat test --project $project --report $fresh.runId --json
Write-Host "Step 9, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 1) {throw "Unexpected exit at 9"}
$failed = $fresh.members[0].runId
.\rsl.bat locate $two.candidateId --project $project --report $failed --port arrival --json
Write-Host "Step 10, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 10"}
.\rsl.bat trace $failed --project $project --port arrival --from 5gt --to 7gt --json
Write-Host "Step 11, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 11"}
$ir = Join-Path $workspace "ir"
New-Item -ItemType Directory -Path $ir | Out-Null
.\rsl.bat ir --project $project --test field.delay.Arrival --stage structure --out "$ir/structure.json"
Write-Host "Step 12, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 12"}
.\rsl.bat ir --from "$ir/structure.json" --stage logic --out "$ir/logic.json"
Write-Host "Step 13, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 13"}
.\rsl.bat ir --from "$ir/logic.json" --stage layout --out "$ir/layout.json"
Write-Host "Step 14, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 14"}
.\rsl.bat ir --from "$ir/layout.json" --stage physical --out "$ir/physical.json" --blueprint "$ir/resumed.rsbp"
Write-Host "Step 15, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 15"}
.\rsl.bat ir --from "$ir/physical.json" --compare "$ir/physical.json" --json
Write-Host "Step 16, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 16"}
.\rsl.bat read "$ir/resumed.rsbp" --section 0,0,0 --part main --json
Write-Host "Step 17, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 17"}
.\rsl.bat diff $one.blueprint $two.blueprint --json
Write-Host "Step 18, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 18"}
.\rsl.bat reuse $two.candidateId --project $project --spec $fresh.specId --parent $one.candidateId --parentSpec $frozen.specId --report $base.runId --json
Write-Host "Step 19, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 19"}
.\rsl.bat job status $oldRun.rootJobId --project $project --json
Write-Host "Step 20, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 20"}
.\rsl.bat job result $oldRun.rootJobId --project $project --json
Write-Host "Step 21, rc $LASTEXITCODE"
if ($LASTEXITCODE -ne 0) {throw "Unexpected exit at 21"}
if($fresh.status -ne "FAIL" -or $base.status -ne "PASS" -or $oldRun.status -ne "PASS" -or $oldSpec.status -ne "PASS" -or $base.specId -ne $oldRun.specId -or $fresh.specId -eq $base.specId){ throw "Unexpected result" }
Write-Host "TUTORIAL PASSED"
