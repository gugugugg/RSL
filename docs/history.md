# 回看、重跑与分支

## 保留哪些文件

要换一台电脑复判，优先[导出完整工程](packages.md#携带蓝图与验收记录)。在本机归档时，保留蓝图和整轮运行目录，包含 `report.json`、冻结计划、观测、执行回执和需要的快照。单独复制 `history.rsev` 可以回看，不能凭这一份文件复判、重跑或恢复快照。

| 看到的文件 | 如何读取 |
| --- | --- |
| 新报告的 `history.requiredCapabilities` 含 `observations.embedded/1` | 工具从 `trace` 指向的 `history.rsev` 读取压缩观测，核对报告与历史索引的声明、运行号和记录。无需另存 `observations.json`。 |
| 旧报告和 `observations.json` 都在 | 保留原目录，照常读取。旧记录不会自动迁移。 |
| 旧版缺少原始观测 | 有可读历史时可做 L1 回看。重新取得完整原件后才能复判。 |

证据位置中的 `observations.json#/…` 仍表示观测内的字段路径。即使整轮只存一份压缩观测，也能按这个位置查回原值。新记录的声明不符、内容损坏或两份原件冲突时，请找回同一轮的完整材料。重建索引无法补回缺失的证据。

## 普通工程

在解压包目录中用 PowerShell 7 执行。示例采用随包工程 `examples/retake` 的 `Arrival` 测试，时间线第 0 刻对 `start` 输入高电平，经两级中继器到达 `arrival`。运行前准备好离线原生引擎。若已拿到 `.rsev`，直接把 `history show` 中的 `$run` 换成文件路径。

```powershell
$project = Join-Path $PWD 'examples/retake'
$test = 'Arrival'
$built = .\rsl.bat compile --test $test --project $project --json | ConvertFrom-Json
$base = .\rsl.bat test $test --project $project --blueprint $built.blueprint --checkpoints '[0,2]' --offline --json | ConvertFrom-Json
$run = Split-Path $base.report
.\rsl.bat history show $run --at 2gt --phase pre --json
.\rsl.bat history show $run --at 6gt --phase tick --trial default --json
$child = .\rsl.bat history restore $run --project $project --at 2gt --offline --json | ConvertFrom-Json
.\rsl.bat history compare $run $child.report --json
```

对已有运行可以传运行目录、报告、独立 `.rsev` 文件，或在 `--project` 下传运行号。上例在 `pre(0)` 和 `pre(2)` 采集快照，按原输入从 `pre(2)` 恢复。第 6 刻可查到 `dispatch`、`repeater` 和 `power` 事件。原输入的完整比较应返回 `identical=true`。

每刻依次为推进事件 `tick`、动作前采样 `pre`、脚本动作 `action`、动作后采样 `post`。默认的 `pre` 附带本次推进事件，`post` 附带本刻动作及其读回。事件保留原阶段，若有 `samplePhase` 则按该字段归入相应采样。`--phase any` 合看本刻。`--trial` 可筛选试次。

`installation` 是原生安装时回读的分区、端口和格子，用 `local`、`world` 对照相对和实际坐标。指定时刻的值看 `trials[].samples`，事件看 `trials[].events`，物品库存和最近一次实体位置看 `history.boundaries`。缺采样会标明 `MISSING_SAMPLE`。没有事件和没有记录是两种不同的情况。

| 操作 | 结果与所需材料 |
| --- | --- |
| L1 回看 | `history show` 读取归档本身，保留运行号、时段、安装、采样、事件和可重建的库存。缺冻结输入或外部底本已改变时，恢复请求返回 L1 并列出原因。 |
| L2 重跑 | `history restore` 使用冻结的候选、档案和试验脚本重新执行，重新取得现场值并驱动后续操作。只有证据比对一致才标 L2。 |
| L3 恢复 | 在原生试验时用 `--checkpoints '[2,6]'` 指定动作前边界。重新运行至该边界，校验脚本游标和环境，在支持的状态范围内装入快照并回读，再从本刻动作继续。仅在快照确实应用且核对一致时标 L3。 |
| 分支 | `history branch` 另设输入，前缀比至 `pre(at)`，同刻动作从子运行开始。父子各有运行号和验收结果。 |

以下分支把第 0 刻的输入改为低电平。限定 `--at 0gt` 的比较包含推进到该边界时的全部事件和 `pre(0)`，排除同刻动作。去掉 `--at` 会比较完整轨迹，`firstDifference` 指出最早发生差异的阶段、数据位置和两侧原值。

```powershell
$inputs = Join-Path $project 'out/branch-inputs.json'
'[{"port":"start","value":false}]' | Set-Content -LiteralPath $inputs -Encoding utf8NoBOM
$fork = .\rsl.bat history branch $run --project $project --at 0gt --inputs "@$inputs" --offline --json | ConvertFrom-Json
.\rsl.bat history compare $run $fork.report --at 0gt --trial default --json
.\rsl.bat history compare $run $fork.report --json
```

此例的前缀比较应相同，完整比较的首次差异在第 0 刻 `action` 阶段。子运行取消了上升沿，原测试期望的到达时间无法满足。查看 `$fork.level` 判断恢复方式，查看 `$fork.status` 判断机器是否通过这次测试。

通过本地服务或 MCP 调用 `history_show(runId, at, phase, trial)` 与 `history_compare(parent, child, at, trial)` 使用相同边界。Python SDK 采用 `client.history_show(run, 2, phase="pre", trial="default")` 和 `client.history_compare(parent, child, at=2, trial="default")`。两者的试次参数与比较边界可省略。

实测快照包含中继器计划刻、移动掉落物、库存和红石波形。快照覆盖范围随运行记录保存在 `history.snapshots`。需要额外 AI 状态的实体、玩家控制器、缺失的计划刻数据或档案不匹配会给出降级原因。若装入后产生差异，保留失败尝试，再用新的运行号从底本重跑并比对。历史文件不能替代缺失的世界底本。

迁移归档后，先看 `trials[].history.snapshots[]`。其中 `saved` 记录采集时是否写入成功。带 `path` 的条目另有 `available`，表示当前运行目录下能否读取该文件。若只搬走历史文件，原快照留在旧目录，读回会显示 `available=false` 和 `availabilityReason=SNAPSHOT_FILE_MISSING`。能打开文件后，恢复命令还会校验档案、世界与脚本状态。

按原输入恢复会保留冻结的规格修订、原验收组和所选成员角色。分组验收时请用具体成员的运行号，查看 `branch.baseGroupRunId` 可回到原验收组。新运行有自己的回执。改变输入会生成新的诊断规格，原验收的来源仍记录在 `branch` 中。

## 早期专用装置

以下命令复查早期实验。请先检出[保留原始记录的标签](https://github.com/gugugugg/RSL/tree/v1.4-preview.1)，在该副本根目录用 JDK 25 和 PowerShell 7 执行。已有证据放在 `evidence/05/history`，每个运行号占一个目录。下面先构建离线核对工具，再复制一份结果复验。核对器会重建索引和摘要。

```powershell
.\gradlew.bat :rsl-sim:classes
$cache = $env:GRADLE_USER_HOME ?? "$HOME/.gradle"
$gson = (Get-ChildItem "$cache/caches/modules-2/files-2.1/com.google.code.gson/gson/2.15.0/*/gson-2.15.0.jar" | Select-Object -First 1).FullName
$cp = "rsl-sim/build/classes/java/main;rsl-core/build/classes/java/main;$gson"
$tool = 'dev.rsl.history.History'
$dir = (New-Item -ItemType Directory ".lab/check-$([guid]::NewGuid())").FullName
Copy-Item evidence/05/history/* $dir -Recurse
java -cp $cp $tool verify $dir
java -cp $cp $tool show "$dir/branch" 2 pre
java -cp $cp $tool show "$dir/branch" 2 post
java -cp $cp $tool compare "$dir/baseline" "$dir/swap"
```

重新启动原生实验用 `java -cp $cp $tool capture ".lab/fresh-$([guid]::NewGuid())" --offline`。离线执行需提前备齐游戏、Fabric、Loom 与 Gradle 依赖。程序通过 `scripts/Run-World.ps1` 在不同进程启动各组。Java 调用入口为 `History.capture(results, launcher)`，回调按 `mode, runId, input` 接收字符串，写入 `results/runId`。输出摘要为 `history.json`。

| 能力 | 在这个装置上的判据 |
| --- | --- |
| L1 回看 | `show` 只读单个 `history.rsev`。首行给出初始方块、脚本、种子和游戏规则。后续各行记录变化的观测字段和按序事件，可回看所选边界的方块、红石读数、移动物品、容器和本刻事件。 |
| L2 重跑 | 新进程重新安装双延时线、3 颗移动钻石、漏斗与箱子，从 0 gt 执行相同脚本。对齐全部边界和事件，保留首次分歧。 |
| L3 续跑 | 独立进程读取 `baseline/boundary.rssp`。从 `pre(2)` 到 `post(40)`，核对起始方块、输入脚本、档案、游标、78 个边界和 24 条事件。计划刻按剩余延时、优先级和同优先级相对顺序恢复。 |
| 分支 | 先核对原输入续跑，再从同一 `pre(2)` 切断 B。保留父运行号，动作只执行一次。单独与从头采用该脚本的 `branch-origin` 比较。 |

每刻的顺序是原生更新、`pre`、脚本动作、`post`。同阶段保留服务端序号。缺队列和档案不符在写入世界前即改为重跑。若续跑产生差异，保留分歧记录，在另一个运行号从头重跑。得不到相同结果时只能回看原记录。

L3 覆盖主世界单区块内这个装置的相对时间段。完整清单见 `baseline/coverage.json`。比较移动物品 UUID、年龄、数量、位置与速度，以及铁锭数量和漏斗冷却。全局随机源、绝对世界时钟、其他实体和区块、装置外的方块事件及渲染状态未纳入。通用候选的 `observations.json` 可以用来比对边界和事件，不能据此推定候选也具备这套续跑能力。

跨维度到达另用 `relay` 模式，启动方法和落点见 [A06 复验记录](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/evidence/05/history/README.md)。

独立世界的输入、区域覆盖、场地校验、多玩家和区块加载复验见 [独立世界实测](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/evidence/05/world/README.md)。
