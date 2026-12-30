# I1 候选发布中断复验

2026-12-30 在 Windows、JDK 25.0.2 上复验。使用 `.lab/wide14/k02` 的工具依赖与示例，编译器替换为含 `Output.writeStages` 的本地构建。每次只运行一个 JVM，探针使用 192 MiB 堆、一个活动处理器。验证范围为工具层的候选发布和读取。

在仓库根目录执行以下命令。脚本会复制示例、隔离登记目录，并将本轮目录打印为 `work`。可用 `-Distribution`、`-Compiler`、`-JdkHome` 指定发行目录、编译器 JAR 和 JDK 25 根目录。

```powershell
pwsh -NoProfile -File evidence/wide-v14/publish/run.ps1
```

## 实测

本轮工作目录为 `.lab/wide14/publish/20261230-203002-518`。在 `logic-lab` 副本中加入原 `logic/src/logic.rsl`，按 `rsl-1.0-draft.4` 编译 `demo.logic.Truth`。沿用该父件生成增量子件。

| 步骤 | 观察 |
| --- | --- |
| 写入中断 | 写入进程在新蓝图回读相等、尚未写配套文件时调用 `Runtime.halt(57)`。进程退出码为 57，正式路径和 `.files` 均不存在，尚未登记子件 |
| 新进程重开 | 直接用底层 ZIP 读取器核实临时文件有 98 格、父 ID 正确。工具 `blueprint_read` 按正式路径和新 ID 均返回 `MISSING_CANDIDATE`，按暂存路径读取和 `spec_read` 均返回 `UNPUBLISHED_CANDIDATE` |
| 原件与单独文件 | 父件按路径、ID 和原规格可读，逐字节比对仍与中断前一致。复制到独立路径且不带配套文件的 `.rsbp` 可读 |
| 较晚中断的模拟 | 在隔离目录手工登记指向缺失正式路径的索引。该 ID 返回 `MISSING_CANDIDATE`，同一路径由另一候选重用后返回 `CANDIDATE_MISMATCH` |
| 正常取消 | 在回执写好后、发布前取消。该 ID 和正式路径均不可读，未留下 `.files`。同一路径重试无测试的 `demo.logic.HalfAdder` 可按路径、ID 读取，`spec_read` 返回 `MISSING_SPEC` |
| 旧修订 | 分别按原有 `draft.2`、`draft.3` 编译 `demo.logic.Truth` 和 `demo.berth.Crossing`。两件均按路径、ID 读回原修订。重开进程退出码为 0 |

本轮父件为 `candidate-35b154c6-0c5a-4b21-a400-3380fa071c1e`，真实中断件为 `candidate-2121e06d-1bfd-4baf-a06a-60ac126a65c8`，同路径重试件为 `candidate-9ea8a32e-73f8-4bc6-ac2d-e5031ee89ca7`。复验时各次编译会产生新 ID。
