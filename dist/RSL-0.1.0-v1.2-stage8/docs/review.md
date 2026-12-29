# 按原判据复核一台机器

## 先核对三个身份

| 字段 | 表示什么 | 何时要重新取值 |
|---|---|---|
| `designId` | 入口、展开参数与相关设计定义 | 更改相关设计或生成参数后 |
| `candidateId` | 本次选定的具体实物 | 换另一个布局、实现或修订后的副本时 |
| `specId` | 验收组、判据、输入策略和适用条件 | 修改测试辅助函数、覆盖要求或组合关系后 |

另看 `profileId` 确认目标档案，按 `revision` 找到源文。每一次实际试验都有自己的 `runId`。整组还带有组运行号，各项通过 `member` 和 `role` 关联到候选。对同一份已记录的观测重新求值时运行号不变。

例如，原机实际在 10gt 抬升，期望为 8gt。把测试辅助函数改为返回 10gt 后，新规格可以通过。按旧规格号重跑仍会得到迟到 2gt。若只调机器使它 8gt 抬升，情况就会反过来。

## 在同一组条件下重测

在发行包根目录用 PowerShell 操作。首次运行前按[离线引擎](engine.md)准备依赖。这里用两项测试分别检查双路延时和两路相互隔离。

```powershell
$p = (Resolve-Path examples/implementation).Path
$c = .\rsl.bat compile --project $p --test Timing --json | ConvertFrom-Json
$group = Join-Path $p 'checks.json'
'{"all":["Timing","Isolation"]}' | Set-Content $group -Encoding utf8
$f = .\rsl.bat freeze --project $p --group "@$group" --blueprint $c.candidateId --revision $c.revision --json | ConvertFrom-Json
$old = .\rsl.bat test --project $p --blueprint $c.candidateId --spec $f.specId --offline --json | ConvertFrom-Json
$old.members | Select-Object test, role, status, runId
```

两项必须同时通过。使用 `any` 可预先声明择一关系。要允许不同场地使用不同机器，冻结时在叶子中声明各自的 `role`，并用 `--bindings` 给出角色与候选的对应表。一个角色只绑定一份候选。预算影响能否跑完，不改变判据。

用已授权实现替换右路，指定原始失败的运行号。`impl-repair` 会等待修复结束。通过 MCP 或 Python 发起 `design_impl_repair` 时先取得任务号，再查询进度、事件和结果。见 [MCP 工作流](mcp.md)。

```powershell
$choices = Join-Path $p 'implementations.json'
'["Fast"]' | Set-Content -LiteralPath $choices -Encoding utf8NoBOM
$fix = .\rsl.bat impl-repair --project $p --blueprint $c.candidateId --base-revision $c.revision --report $old.runId --instance b --implementations "@$choices" --json | ConvertFrom-Json
$fix.runs | Select-Object stage, test, runId, status
```

修复过程会重新执行原组。需要再做一次独立试验时选择 `--spec` 或 `--spec-from-run` 其中一个。下例即使选中的是原组的第一项，也会重测整组。

```powershell
$repeat = .\rsl.bat test --project $p --blueprint $fix.blueprint --spec-from-run $old.members[0].runId --offline --json | ConvertFrom-Json
$repeat.members | Select-Object test, candidateId, specId, runId, status
```

## 只读复核

`review` 读取报告、冻结定义、实际蓝图和原始观测，检查运行身份后再判定。可以列入旧机器和附加诊断的报告。每次复核只提供一个主批次，不能从多次运行中各挑一项拼成整组。此操作不启动世界，`freshRuns` 为零。

```powershell
$refs = Join-Path $p 'reports.json'
ConvertTo-Json -InputObject @($repeat.members[0].runId, $old.members[1].runId) | Set-Content $refs -Encoding utf8
.\rsl.bat review --project $p --blueprint $fix.blueprint --spec $f.specId --reports "@$refs" --json
```

这里只提供了新机第一项。即便原机第二项通过，新机仍会显示“原验收未完成”。换成 `@($repeat.runId)` 就能检查一整组。程序可以使用 `acceptance_review`，Python 对应 `client.acceptance_review(reports, project=p, blueprint=bp, spec_id=spec)`。

| 返回字段 | 看什么 |
|---|---|
| `members`、`unexecuted` | 每项所选实物、判定及缺失原因。存在明确反例时，`FAIL` 和未执行项可以同时出现 |
| `previousCandidates`、`regressions` | 旧机证据及原本通过、现在失败的成员 |
| `supplemental` | 附加规格诊断。即使它失败，也单独保留实际反例 |
| `directCounterexamples` | 同一实物、角色、环境和输入策略下，重查该次观测直接违反的原断言。不能由此推定其他项通过 |
| `excluded` | 重复引用、缺当前执行凭据、纯夹具、历史或分支记录 |

若冻结依赖或者场地修订缺失，先通过 `spec` 查看缺项。补回指定修订后才能执行原组。已有报告可经 `test --report` 独立复判。只拿到最终的输出值，无法补回缺失的时序事件或独立样本。
