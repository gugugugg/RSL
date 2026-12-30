# 码头的两盏信号灯

这里有两台机器。仓库的占用标记由 `WarehouseDark` 检查。码头的登船信号由 `QuayBoarding` 检查。两者共享元件定义 `Marker`。

先按[本地引擎说明](../../docs/engine.md)准备依赖，在解压后的发行包目录中打开 PowerShell 7。工程默认入口是仓库，指定 `QuayBoarding` 后编译器根据测试声明选择码头。主信号初始为低，备用信号也为低。第 6gt 应为一高一低，因此原机测试会失败。

```powershell
$project = (Resolve-Path examples/quay).Path
$c = .\rsl.bat compile --project $project --test QuayBoarding --json | ConvertFrom-Json
$c | Select-Object entry, candidateId, specId
$r = .\rsl.bat test --project $project --blueprint $c.blueprint --spec $c.specId --offline --json | ConvertFrom-Json
$r.diagnostics
```

检查编译入口为 `atelier.quay.QuaySignals`。用原始报告定位原因并预览修复。

```powershell
.\rsl.bat diagnose --project $project --report $r.report --blueprint $c.blueprint --json
$draft = .\rsl.bat repair-preview --project $project --report $r.report --blueprint $c.blueprint --json | ConvertFrom-Json
$draft.lastPreview | Select-Object changes, physicalChanges, applicable, proposalId
```

工程只允许调整 `berth.armed`。确认预览中只有主信号拉杆的 `powered` 从 `false` 变成 `true`，然后执行修复并读取新报告。

```powershell
if ($draft.status -ne 'PREVIEW' -or -not $draft.lastPreview.applicable) { throw '请核对预览结果' }
$fixed = .\rsl.bat repair --project $project --report $r.report --blueprint $c.blueprint --root-job-id $draft.rootJobId --proposal-id $draft.lastPreview.proposalId --offline --json | ConvertFrom-Json
$fixed.attempts | Select-Object stage, runId, specId, status
if ($fixed.status -eq 'PASS') {
    .\rsl.bat test --project $project --report $fixed.attempts[1].report --blueprint $fixed.lastPatch.blueprint --json
}
```

应先复现原故障，再看到新候选的主信号和备用信号都通过原断言。最后一条 `test --report` 读取修复时产生的观测。通过 [MCP](../../docs/mcp.md) 操作时，依次调用 `design_diagnose`、`design_repair_preview`、`design_repair`。从 `job_result` 中读取 `result.attempts` 并核对两次试验的规格号。

对照实验可以把入口显式指定为 `atelier.quay.Warehouse`，同时选择 `QuayBoarding`。这两项互相冲突，工具应拒绝组合，不会把仓库测试的结果当成登船信号已经修好。
