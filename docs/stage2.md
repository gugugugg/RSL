# 在不同候选上复测同一组要求

这个练习用两级中继器传递一个上升沿。第一项验收要求输出在第 6 个游戏刻接通，第二项要求没有输入时保持安静。目标是把这两项一起锁定，换一份源码后仍能用同一把尺子测量。

在解压目录下打开 PowerShell 7。静态操作需要 Java 25。生成新观测还需要按[引擎说明](engine.md)准备本机依赖。下列命令会在 `work` 中创建副本，随包示例保持原样。

## 一、保存原组

```powershell
$workspace = Join-Path (Get-Location) ("work/retake-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $workspace | Out-Null
$project = Join-Path $workspace "project"
Copy-Item -LiteralPath "examples/retake" -Destination $project -Recurse
$group = Join-Path $project "group.json"
$one = .\rsl.bat compile --project $project --test field.delay.Arrival --json | ConvertFrom-Json
$frozen = .\rsl.bat freeze --project $project --blueprint $one.candidateId --revision $one.revision --group "@$group" --json | ConvertFrom-Json
$frozen | Select-Object specId, revision, rule
$frozen.members[0].scenario.dependencies.requiredDefinitions
```

`group.json` 用 `all` 连接 `field.delay.Arrival` 和 `field.delay.Quiescent`。首项中的 `goal()` 会调用 `window()`，两层定义都随规格保存。编译得到的单项和完整组各有自己的 `specId`。

| 想确认什么 | 对照什么 |
|---|---|
| 当时的源码与锁 | `revision` 标识工程修订，`profileId` 标识目标档案 |
| 构造是否相同 | `designId` 标识设计。只改断言时它保持不变 |
| 准备用哪件实物 | `candidateId` 指定保存下来的蓝图。初装、槽位、实体都在这里 |
| 按什么判断 | `specId` 指向整组判据，`planId` 绑定一次成员执行所需的具体计划 |
| 哪次运行得出结论 | 组的 `runId` 等于 `groupRunId`。每个成员另有独立的 `runId` |
| 哪份施工记录 | `deploymentId` 关联世界、候选、安装映射与 `planRevision` |
| 经费如何计算 | `rootJobId` 对应整个任务及续办记录 |

同一工程内可用编号或路径。默认候选在 `out/candidates`，运行在 `out/runs`。索引在工程的 `.rsl/acceptance` 下。指定 `RSL_STATE_HOME` 后，各客户端需使用相同的目录。换电脑时用 `pack` 和 `unpack` 恢复工程与所选资料。

## 二、换修订，区分新旧要求

```powershell
$base = .\rsl.bat test --project $project --blueprint $one.candidateId --spec $frozen.specId --offline --json | ConvertFrom-Json
$src = Join-Path $project "src/rack.rsl"
$text = Get-Content -LiteralPath $src -Raw -Encoding utf8
$text.Replace("return 6gt", "return 8gt") | Set-Content -LiteralPath $src -Encoding utf8NoBOM -NoNewline
$two = .\rsl.bat compile --project $project --test field.delay.Arrival --json | ConvertFrom-Json
$oldSpec = .\rsl.bat test --project $project --blueprint $two.candidateId --spec $frozen.specId --offline --json | ConvertFrom-Json
$member = $base.members[1].runId
$oldRun = .\rsl.bat test --project $project --blueprint $two.candidateId --spec-from-run $member --offline --json | ConvertFrom-Json
$fresh = .\rsl.bat test --project $project --blueprint $two.candidateId --revision $two.revision --group "@$group" --offline --json | ConvertFrom-Json
$base,$oldSpec,$oldRun,$fresh | Select-Object status,specId,runId
$fresh.members[0].checks[0].edge
```

| 选择 | 两项结果 | 实测上升沿 |
|---|---|---|
| 原组 | PASS、PASS | 6gt |
| 按原规格号复测 | PASS、PASS | 6gt |
| 按原组里第二个成员的运行号复测 | PASS、PASS | 6gt |
| 按新修订建立同名组 | FAIL、PASS | 6gt，要求 8gt |

最后一条测试的退出码 1 是预期结果。四个组号和八个成员运行号各自不同。测试名或组、`--spec`、`--spec-from-run` 三种选法互斥。传修订号可以发现源码在准备到执行之间被改动。冻结定义、世界底本、目标接口或固定位置不匹配时，检查诊断里的具体缺项。

```powershell
.\rsl.bat spec --spec-from-run $member --project $project --json
.\rsl.bat test --project $project --report $fresh.runId --json
$failed = $fresh.members[0].runId
.\rsl.bat locate $two.candidateId --project $project --report $failed --port arrival --json
.\rsl.bat trace $failed --project $project --port arrival --from 5gt --to 7gt --json
```

`--report` 只复算原观测。它会核对绑定、成员次序和原生运行回执。查波形或事件需要指定成员运行号。位置查询的 `source`、`upstreamSource`、`effectiveValue`、`upstreamValue` 区分当前格和上游实参。有多条可能路径或缺少证据时，未知来源会留空。

## 三、角色与输入

同一角色的成员共用一个候选。`all` 要求子项全通过，`any` 允许任一子项通过。可以嵌套，失败的子项仍在结果里。没有角色名时使用 `dut`。在组文件中预先写出角色，才能给不同角色分别指定候选。下面的两项可配合 `--bindings "@角色映射.json"`，映射是以 `west`、`east` 为键，候选号或蓝图路径为值的对象。

```json
{"all":[{"test":"field.delay.Arrival","role":"west"},{"test":"field.delay.Quiescent","role":"east"}]}
```

需要为单个成员传测试形参时，在该成员内写 `testParameters` 对象。对应的机器形参受工程编辑范围和验收约束限制。绑定到固定槽、锚点和区域的条件会在重测前检查。用例中的注入、临时驱动和玩家动作保存在计划与历史里。

`examples/dispatch` 同时提供固定日程和反馈策略。对 `lag` 分别取 `1rt` 和 `2rt`，按原组执行。固定日程都在 4gt 驱动 `start`。反馈策略在 `post(3)` 或 `post(5)` 首次读到 `ready`，下一刻才驱动 `start`。查看各成员[原始观测](history.md#保留哪些文件)里的 `trials[].feedback` 和 `driveReadbacks`。同刻命令保留各次请求顺序及读回。反馈会改变后续输入时，直接使用原版试验。

复制世界会保留基线修订和文件清单。原生检查发现已用规则变化时，查看 `profile-check.json` 与 `active-profile.json`。把现场档案放进新工程副本的目标档案路径，重新编译和冻结后再测。不要覆盖用于旧报告的档案。缺少外部底本时仍可离线查看已保存的观测。

## 四、从中间结果继续

下面继续使用第二步的工程。每条命令都可独立执行，不依赖上一个 Java 进程。中间文件包含后续生成所需的定义与档案。v1.5 的常规编译把布局与物理结果压缩为 `ir/layout.json.gz` 和 `ir/physical.json.gz`。下例通过 `ir --out` 单独导出各阶段的 JSON 文件。

```powershell
$ir = Join-Path $workspace "ir"
New-Item -ItemType Directory -Path $ir | Out-Null
.\rsl.bat ir --project $project --test field.delay.Arrival --stage structure --out "$ir/structure.json"
.\rsl.bat ir --from "$ir/structure.json" --stage logic --out "$ir/logic.json"
.\rsl.bat ir --from "$ir/logic.json" --stage layout --out "$ir/layout.json"
.\rsl.bat ir --from "$ir/layout.json" --stage physical --out "$ir/physical.json" --blueprint "$ir/resumed.rsbp"
.\rsl.bat ir --from "$ir/physical.json" --compare "$ir/physical.json" --json
.\rsl.bat read "$ir/resumed.rsbp" --section 0,0,0 --part main --json
.\rsl.bat diff $one.blueprint $two.blueprint --json
```

结构层保存展开顺序、实例、约束与手搭内容。逻辑层连接端口并校验网络。布局层选择实现并落实位置。物理层列出世界安装所需的格、初装和实体。要查一处变化，保留上版同级文件，把 `--compare` 后面的路径换成旧文件。查看 `comparison.changed`、`invalidated` 以及依赖原因。只比较同一份文件时，两张列表都应为空。

`read --full` 读整包，`--section` 按 16 格分节，支持负坐标。`diff` 里的 `changes` 包含来源、端口、附属、操作意图等差异。`physicalChanges` 只列实物变化。对换两个库存槽时能读出原槽和新槽。

`effectiveObligations` 列出本候选和原验收共同要求的事实。调用方、公开契约、验收和私有实现分别保留归属、触点、捕获值和索引。原验收要求 3gt、当前调用方要求 9gt 时两项都要查。换实现只撤去不再适用的私有项。缺乏实测证据的延时硬条件保留 `UNKNOWN`，会影响最终判定。第 4 阶段的 R405 负责通用边沿配对。

## 五、分开查看复用与经费

```powershell
.\rsl.bat reuse $two.candidateId --project $project --spec $fresh.specId --parent $one.candidateId --parentSpec $frozen.specId --report $base.runId --json
.\rsl.bat job status $oldRun.rootJobId --project $project --json
.\rsl.bat job result $oldRun.rootJobId --project $project --json
```

`compatibility` 分列读取、编译、复测和部署。再看 `staticReuse`、`physicalReuse`、`evidenceReuse`。外观相同的候选可以合并物理工作，但更换验收后，旧样本可能一条也用不上。重复提供同一运行号不会增加独立样本数。用 `--fresh` 声明本次必须新跑。

首次调用用 `--budget "@预算.json"` 设置限额。例如 `{"work":10000,"simulationTicks":96}`。续办用 `--root-job-id` 指定原根任务，Python 对应 `root_job_id`，Java 和 MCP 对应 `rootJobId`。四级 IR 续编会自动带上原任务号。若没有原账本，只有显式 `--new-task` 才能从该中间结果另起任务。查看进度、离线复判和同级比较不消耗额度。

`budget.used` 是实际开销，`allocated` 是尚未结算的预留，`remaining` 是可用余额。原生运行按最长日程预留，结束后按 `advancedGt` 结算。确认服务端未开始的预留会退回。若已经开始但缺少最终读数，未结算量会保留。关闭客户端后可用相同状态目录继续查询任务，查看 `completed`、`unfinished` 和 `attempts`。

更多操作见[命令行与工具](tools.md)、[Python SDK](sdk.md)及[工程打包](packages.md)。
