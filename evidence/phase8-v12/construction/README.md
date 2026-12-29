# 游戏内投影、施工与原版交付

[施工使用说明](../../../docs/build.md) 给出玩家与外部工具的操作步骤。[覆盖清单](coverage.json) 按 C01–C27、P10、P13 列出可复查范围。单独查看某次结果时，先按候选号、部署号、计划修订号和世界号核对是否是同一项施工。

## 无面板交付包的 A07 与 A08 复验

[本轮索引](records/stage8-mcp/index.json)列出的八项复验全部通过。工作副本与 `RSL-0.1.0-v1.2-stage8.zip` 内的 135 个文件逐个比对一致。运行环境为 Minecraft Java 26.4.1 的独立服务端进程。两名自动测试玩家通过 Netty EmbeddedChannel 编解码 PLAY 命令和方块交互包。服务端夹具负责准备位置、物资及中断条件。真人参与数为 0，图形客户端本轮未运行。

- [双人操作](records/stage8-mcp/connections/connections.json)记录 3 次连接和 47 条命令。[事件表](records/stage8-mcp/connections/events.json)可核对断线和重连后旧授权均失效、旧修订被拒绝。[争料](records/stage8-mcp/connections/competition.json)中两个部署只消耗了最后一份材料，另一处返回 `MISSING_MATERIAL`。
- [分区作业](records/stage8-mcp/freight/worksite.json)由两名测试玩家先完成分区，再完成整体。另一项生存施工从同一背包的两个槽位各取 4 件和 3 件，从授权箱取 7 件，连同原有 2 件，最终共 16 件。临设已拆除。[现场核对](records/stage8-mcp/yard/site-audit.json)包含同维度重叠和跨维度挂载，也记录了保留 64 颗钻石时比较器的输出。

- [中断](records/stage8-mcp/interrupt/recovery.json)、[重连](records/stage8-mcp/reconnect/recovery.json)和[恢复](records/stage8-mcp/restore/recovery.json)分三次启动，分别记录同五份计划的状态。只扣料、只放置和现场冲突先暂停对账。另两份分别未执行、已执行完成。再次修订后五份计划的新增操作数均为 0。[账本](records/stage8-mcp/restore/ledger.json)保存补办决定。
- [施工实物](records/stage8-mcp/circuits/circuits.json)含半加器 98 格、计数器 318 格。先下载[施工存档](records/stage8-mcp/vanilla/RSL-construction.zip)或[原版存档](records/stage8-mcp/vanilla/Vanilla-circuits.zip)，按下文“原版存档”中的坐标操作。两个 ZIP 共有 34 份内容相同的文件。原版副本移除了 RSL 目录和数据包，启动过程未重装机器，详见[交接单](records/stage8-mcp/vanilla/handoff.json)。
- [原版服务端记录](records/stage8-mcp/vanilla/summary.json)有 162 项核对和 [56 次空手拨杆](records/stage8-mcp/vanilla/interactions.json)。三个区块均先卸载再重读，含开关与支撑的 427 格状态一致。计数值重载前后均为 3，下一次上升沿变为 4，复位归零后下一次计数为 1。

[空间联测](../space/records/mcp/linked-final.json)中的 `grid`、`reopen` 和 `freight` 沿用 `terminal-mcp` 预编译候选。施工加载这三份原件，保留原候选号。正式包的模组和核心库与预编译时相同。两次打包之间变更的是工具 JAR、两份工具说明与文件清单。

## 早期版本对照

RSL 0.1.0 v1.2-stage8 在 Minecraft Java 26.4.1 上完成了 15 组串行复核和一次单独的客户端投影复核。[运行索引](records/stage8/index.json) 列出每组状态、耗时、加载的模组和操作方式。下文的观察文件均相对 [records/stage8](records/stage8/)。

- [缺依赖的界面](records/stage8/projection/unavailable-dependencies.png) 使用 [模组安装的原件](records/stage8/modded/Bench.rsbp)。卸下提供方后，客户端列出两种方块及一种物品。服务端拒绝建单并保留同一位置的绿宝石块。
- [两位测试玩家的交互记录](records/stage8/connections/events.json) 包括三次连接和 59 条事件。查看 [重开后的账本](records/stage8/restore/ledger.json) 可核对未决意图、单边补办和最终库存。
- [旋转后的货运](records/stage8/freight-view/retest.json) 和 [移位后的传送门](records/stage8/portal-view/retest.json) 在指定停服存档副本上通过。对应的原始候选与计划仍可查阅。
- [带部署资料的施工存档](records/stage8/vanilla/RSL-construction.zip) 和 [无模组存档](records/stage8/vanilla/Vanilla-circuits.zip) 来自同一轮施工。半加器 98 格，计数器 318 格。原版进程完成 [56 次生存交互](records/stage8/vanilla/interactions.json) 与 [162 项核对](records/stage8/vanilla/summary.json)，区块重载前后比较了含开关及支撑在内的 427 格状态。

## 读记录

| 要核对的结果 | 从哪里开始 |
| --- | --- |
| 候选是否在换试验时被改写 | `choices/choices.json` 记录同设计两条路线、源偏好和搜索次序。同两份 `CableA.rsbp`、`CableB.rsbp` 用于 `projection/placement-review.json` 与 `yard/worksite.json` 的 `choices`。 |
| 投影实际显示什么 | `projection/` 有锁定图、切片图、缺项轮廓和切换维度的客户端截图。`placement-review.json` 关联锚点、差异页、冲突轮询、嵌套实例和源码。`cross-dimension.json` 记录往返下界和主世界后的分区与同一部署号。 |
| 现有方块、库存、临设和保护 | `yard/worksite.json`、`yard/site-audit.json` 覆盖生存消耗、矿物掉落、拉杆、审批清除、受保护或未加载区域、旧库存、漏斗锁定、实体重复绑定和原料展开。`delivery` 单列静态读回、初装、启动和功能，保留一次预期失败的启动读数。 |
| 多人协作与抢占 | `connections/events.json` 记录两名测试玩家与重连操作。`tuning.json` 记录调档、引入并绑定实体。`freight/worksite.json` 中的 `team` 记录按分区授权的两人如何预览各自的变更并分批完成。|
| 重启恢复 | 按 `interrupt`、`reconnect`、`restore` 顺序读三份 `recovery.json`，同一意图覆盖未执行、只扣料、只放置、两者都做和第三方改动。末轮检查重授权、单边补偿和重复提交。 |
| 正式施工和演练 | `spill`、`spill-live` 从同一停服现场各建一份副本。一份观察泄漏与提前伸出，另一份验证原顺序和批量，拒绝复用已失配的结果。实验使用隔离副本，未写入玩家存档。 |
| 移位与旋转后是否要重试 | `freight` 和 `portal` 留下原计划及新部署。`freight-view/retest.json` 与 `portal-view/retest.json` 从已建存档派生试验视图，保留原候选、来源、部署变换、实测档案和副本观测。新视图有自己的候选和规格编号。 |
| 外部模组是否仍有效 | `modded/modded.json` 有三次记录。独立模组注册带 `enabled` 属性的发射方块、接收方块、带组件的物品和两类标签。第一次实际安装，第二次在存档副本反转注册次序后操作开关，第三次仅把物品上限由 24 改成 32。原槽仍为 12 件，施工预览、新计划和旧计划继续写入均要求重验。 |

P13 由[施工记录](records/stage8/modded/modded.json)和[工具端复验](../operators/records/profiles/verification.json)共同核对。两组工程使用相同的外部设备和三份档案。注册顺序改变后，档案号保持不变。只有物品上限改动后，工具预检、原生试验和施工才要求重新编译。施工端保留两项原档案观测，新档案的启动与功能显示 `NOT_RUN`。工具端另存了新候选，原报告可按 `retained` 对应的运行号回查。

新旧候选的原生试验都测得信号 12，槽 8 均有 12 件 `rsl_yard:gauge`。两次断言都通过。工具无法判定发射方块的完整行为规则，两个整机报告均保留 `UNSUPPORTED_RULE` 和 `INCONCLUSIVE`。P13 核验的是档案差异、重验要求及证据留存。

查账时，在各施工场景的 `ledger.json` 中按部署号查 `plan` 和 `rows`。前者是停服时的计划，后者按实际序号保存意图、操作前后现场和库存以及处理决定。`interrupt`、`reconnect` 与 `restore` 分别保留三次停服时的账本。原版交付两机的计划和账本直接保存在施工存档内。

客户端采用普通 Fabric Loader 加载交付模组和 Fabric Client GameTest。程序发出游戏操作并读取界面与服务端结果。`connections` 经 Netty EmbeddedChannel 和 PLAY 协议调用服务端，其他建造用例通过受控 ServerPlayer 运行相同的命令逻辑。它们用于复查交互和状态变化，真人参与数为 0。受保护边界、搬移玩家、故障中断及回放场景由夹具准备。

## 原版存档

`circuits/circuits.json` 记录每个候选、现场部署、锚点、分批施工格数和开关位置。`vanilla/handoff.json` 对照已停止的施工存档、保留的区域文件和移除的模组。两份 ZIP 来自同一轮停服存档。`RSL-construction.zip` 留有部署资料，`Vanilla-circuits.zip` 移除了 RSL 目录和数据包。解压后将含 `level.dat` 的目录放到独立 Minecraft Java 26.4.1 实例的 `saves` 目录，按 `summary.json` 的 `leverPositions` 与 `portPositions` 前往对应位置。

| 电路 | 拉杆位置 (x, y, z) | 操作 |
| --- | --- | --- |
| 半加器 | a (1025, 129, 1030)，b (1035, 129, 1024) | 两个输入都关时两个输出都关。仅一个输入开时和位亮，两个都开时进位亮。 |
| 四位计数器 | clk (1066, 130, 1030)，reset (1071, 130, 1030) | 在时钟低电平时先设复位，再给一个上升沿。待电路稳定后关闭复位，继续翻转时钟，每个上升沿计一次。 |

`scripts/vanilla/VanillaAcceptance.java` 使用原版服务端和原版依赖读取实际施工区块，先比对输入区域，再用生存模式空手交互包拨杆，核对真值表、复位、递增、回绕、区块重新加载及再次操作。输入不重新安装机器。`vanilla/interactions.json` 记录动作，`waveform.tsv` 记录按游戏刻采样的状态。原版交付范围是本次用原版部件搭成的两台机器。需要外部模组注册的机器应保留提供它们的依赖。

## 从源码重跑

在仓库根目录使用 PowerShell、Python 3、JDK 25 和本地的 Minecraft 26.4.1 引擎。先设置 `JAVA_HOME`、`RSL_ENGINE_HOME`。后者指向含 `engine.json` 和对应原版、Fabric 文件的引擎目录。指定新的工作目录。每次运行都会使用独立游戏目录。以下按顺序复用空间验收的三份候选，避免两次编译得出不同的候选号。

```powershell
$kit = (Resolve-Path 'dist/RSL-0.1.0-v1.2-stage8').Path
$ev = (Resolve-Path 'evidence/phase8-v12/construction').Path
$id = 'construction-' + (Get-Date -Format yyyyMMdd-HHmmss)
$w = Join-Path (Get-Location) ".lab/phase8-v12/construction/$id"
$env:RSL_STATE_HOME = "$w/state"
foreach ($case in 'freight','reopen','grid') {
    python -B "$ev/../space/verify_native.py" --kit "$kit" --case $case --prepare-only --results "$w/$case"
    if ($LASTEXITCODE) { throw "准备候选失败 $case" }
}
```

只复验 A07 和 A08 时，运行下面八项。它们共用一份解压后的交付包，按顺序创建独立服务端。归档时把工作副本与发布 ZIP 逐文件比较，保留账本、实际施工存档和原版副本，并将客户端标为 `NOT_RUN`。

```powershell
$archive = (Resolve-Path 'dist/RSL-0.1.0-v1.2-stage8.zip').Path
python -B "$ev/suite.py" --kit "$kit" --out "$w/run" --freight "$w/freight/candidate.rsbp" --grid "$w/grid/candidate.rsbp" --reopen "$w/reopen/candidate.rsbp" --only yard freight connections interrupt reconnect restore circuits vanilla
if ($LASTEXITCODE) { throw "施工或原版使用复验失败，查看 $w/run/suite.json" }
python -B "$ev/collect.py" --suite "$w/run" --handoff-only --reference "$archive" --out "$w/records"
```

如要连同其他施工场景和客户端投影一起复查，在准备好三个候选后改用以下命令。两种方式各用独立的新工作目录。

```powershell
python -B "$ev/suite.py" --kit "$kit" --out "$w/run" --freight "$w/freight/candidate.rsbp" --grid "$w/grid/candidate.rsbp" --reopen "$w/reopen/candidate.rsbp"
foreach ($case in 'freight','reopen','grid') {
    python -B "$ev/../space/verify_native.py" --kit "$kit" --case $case --resume --results "$w/$case"
    if ($LASTEXITCODE) { throw "原生试验失败 $case" }
}
```

`suite.json` 逐项记录命令、耗时、结果与依赖阻断。`modded.py` 只在该组的测试进程中加载独立模组。若只跑半加器及计数器，可给 `suite.py` 增加 `--only circuits vanilla`，省去准备和重试其他候选。若仅复核部署副本，用 `--only freight-view --reuse <上轮完整目录>` 并指定全新 `--out`。

客户端还需本机预览脚本生成的 `runtime.json`、对应资源缓存和原版客户端 JAR。可用 `client.py --runtime <路径> --client <路径>` 覆盖默认缓存位置。运行会打开独立游戏窗口，脚本通过游戏内测试接口操控它。归档前 `collect.py` 核对交付模组、三处路线编号、维度和各项结果，再检查存档中是否夹带授权或个人配置。

```powershell
python -B "$ev/client.py" --id "$id-ui" --release "$kit" --choices "$w/run/choices" --absent-module "$w/run/modded/Bench.rsbp"
python -B "$ev/collect.py" --suite "$w/run" --client "$w-ui" --out "$w/records"
```

跨进程授权所需的会话文件只存在于各自的本地测试目录。复跑外部接口时可用 `run.py mcp` 配合四端驱动。
