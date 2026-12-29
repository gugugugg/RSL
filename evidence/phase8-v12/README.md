# 第八阶段验收记录

[开发与复核](../../RSL-v1.2-第三至第八阶段开发与复核.md) · [86 项任务](任务复核.md) · [253 条设计要求](条款对照.md) · [程序可读的结果](verification.json) · [工具包](../../dist/RSL-0.1.0-v1.2-stage8.zip)

按工程、候选、规格和运行号查找一次试验。施工时再核对部署号、世界和计划修订号。每个专项保留所用输入与适用条件。对照列中的“已核验”表示列出的操作得到了预期响应，下面的表格单独列出被测机器的实际结果。

## 样本判定

| 样本集 | PASS | FAIL | ERROR | INCONCLUSIVE | 仅测量 | 另计 |
|---|---:|---:|---:|---:|---:|---|
| [A01 空间、挂载和现场](space/records/mcp/terminal-runs.json) | 6 | 0 | 1 | 0 | 0 | 故意触发的场地安装错误 |
| [逻辑与传输](logic/current/release-01-by-terminal-rsl.json) | 22 | 8 | 2 | 0 | 0 | 32 份原生记录在正式包上复判 |
| [正式包复跑 A03](logic/final/review.json) | 7 | 2 | 1 | 0 | 0 | 10 项独立编译并实跑 |
| [原生场景](operators/records/release/rejudge.json) | 32 | 9 | 5 | 4 | 10 | 两个场地拒绝安装，另有记录 |
| [时序](timing/replayed.json) | 11 | 6 | 0 | 3 | 1 | 21 份原始记录与控制项分开 |
| [物流与恢复前一批](history/release-mcp/review/rejudge.json) | 15 | 6 | 0 | 3 | 7 | 按原始条件重判 |
| [物流与恢复联测批](history/final/review/rejudge.json) | 6 | 1 | 0 | 1 | 2 | 10 份记录在正式包上复判 |
| [正式包复跑物流和恢复](history/final/rejudge.json) | 4 | 1 | 0 | 1 | 0 | 6 个新世界，各自保存原件 |
| [独立工程](independent/final/verification.json) | 12 | 7 | 0 | 0 | 0 | 双泊位 5 份和盐场 14 份 |
| [按 MCP 文档运行](operators/records/tutorial/verification.json) | 3 | 2 | 0 | 0 | 0 | 首次故障和原机重现均失败 |

各行有交叉引用和复判，不把它们相加当成独立世界总数。判据与观察有冲突时返回 `FAIL`。激励、环境或试验本身发生错误时保留 `ERROR`。必要证据不全时给出 `INCONCLUSIVE`。只有测量要求的试验单列数值。

| 还需区分的情况 | 例子 |
|---|---|
| 未覆盖 | [NoLoot](history/README.md)死亡结算没有产生掉落，无法试到收集动作。另见[两份自然组](history/release-mcp/natural.json)，每份 1,800gt，有效且零产。 |
| 未执行 | [外部模组的施工复核](construction/records/stage8/modded/modded.json)遇到物品上限变更时拒绝旧档案，未启动的后续步骤保留 `NOT_RUN`。 |
| 证据不足 | [混堆后只转出 8 件](history/release-mcp/controlled.json)只能给出 0 到 8 件的送达范围。整组缺少必要样本时，[补充观测](independent/supplement/README.md)也不能填补。 |
| 中断与取消 | [执行进程中断](operators/records/cross/verification.json)保留 `INTERRUPTED`。主动取消的任务保持 `CANCELLED`。已完成的操作可以重取。 |
| 额度已用完 | [同一根任务](operators/records/budget/verification.json)对复现和复测共计 48gt，重试时保留候选和未完成步骤。 |

## 来源与范围

本次以 [dist 中的 ZIP](../../dist/RSL-0.1.0-v1.2-stage8.zip) 为最终工具包。运行标记均为 `v1.2-stage8` 时，用下面的目录名区分留存副本。

- `terminal-rsl` 对应正式包，使用 Windows 11、JDK 25 和 [Minecraft 26.4.1 目标档案](space/catalog/profile.json)。[135 个文件](operators/records/release/manifest.json)逐个回读。[重新编译 62 项](operators/records/release/recompile.json)、[错误诊断 13 项](operators/records/release/invalid.json)和[逻辑静态检查 85 项](operators/records/release/logic-static.json)从实际源文件出发。旧记录重判保留之前的运行号。
- `terminal-mcp` 是去除模型接入和游戏面板后的前一联测包。[逐项差异](operators/records/release/package-comparison.json)包含两份文档、清单与一个 JAR。JAR 中变化的两个类负责操作入口和候选检查。语言核心、编译器、模拟器和 Fabric 模组内容一致。
- `release-01` 或 `terminal-kit` 是更早的对照。开发期其他批次见各专项说明。历史原件与当前包新建的世界分别列出。原件中的绝对路径描述采集时的工作目录，可用同一运行号找到随附的归档。

## 从哪里复核

| 想看什么 | 入口 |
|---|---|
| 语法和展开、坐标与分区 | [前端](operators/records/front) · [空间编译与安装](space/MCP-复验.md) |
| 逻辑综合、触发和时序边界 | [逻辑](logic/说明.md) · [原生场景](native/说明.md) · [时序](timing/README.md) |
| 事件、历史与原生对照 | [物流与恢复](history/README.md) · [校准的原始读数](operators/records/calibration/readback.zip) · [五种姿态的对照](operators/records/calibration/comparison.json) |
| 选址、重布、成本及对照 | [布线](routing/README.md) · [成本记录](routing/results/cost/calibration.json) |
| 施工和独立运行 | [现场检查](construction/README.md) · [游戏内投影](operators/records/projection/verification.json) |
| 对外工具和陌生工程 | [MCP 路径](operators/README.md) · [独立编写的两份工程](independent/README.md) · [外部库与工程交换](exchange/README.md) |

## 离线核对索引和发行文件

只需要解压复核材料，使用 Python 3.10 或更高版本运行下面的[核对脚本](verify_index.py)。将路径换成保存的发行 ZIP。还可以用 `--folder` 指定解压后的工具包，逐一比对目录和 ZIP 的内容。脚本从各专项结果复算汇总，检查编号互相引用与证据路径，不启动游戏。

```powershell
python -X utf8 -B verify_index.py F:/RSL/RSL-0.1.0-v1.2-stage8.zip
```

## 隔离复测

[源码快照](源码快照.zip)解压后就是构建根目录。[复核材料](复核材料.zip)中的文件相对于本目录排布。两包可在新目录中分别展开到工程根目录和 `evidence/phase8-v12`。完整的历史专项和第一、二阶段脚本保存在原仓库。

使用本地已有的依赖缓存，在源码根目录执行。发行脚本以当前源码重建工具包。然后用新目录运行原生记录的离线复判。需要新世界时，按[操作说明](operators/README.md)准备游戏引擎。

```powershell
.\gradlew.bat --offline clean build :rsl-tools:installDist
$work = Join-Path '.lab' ('audit-' + [guid]::NewGuid().ToString('N'))
pwsh -NoProfile -File scripts/New-Distribution.ps1 -Destination "$work/kit"
$kit = (Resolve-Path "$work/kit").Path
$ev = 'evidence/phase8-v12'
python -X utf8 -B "$ev/native/run_native.py" replay --kit $kit --records "$ev/native/terminal.zip" --out "$work/replay"
python -X utf8 -B "$ev/native/run_native.py" compile --kit $kit --records "$ev/native/terminal.zip" --out "$work/compile"
python -X utf8 -B "$ev/logic/replay.py" $kit "$work/logic" --mode static
```

[源码归档脚本](package_records.py)同时核对清单和每个文件的字节。首次构建需要准备 Gradle、开发依赖与游戏版本资源。运行包与复核材料均不附带游戏引擎、玩家私人存档或模型。
