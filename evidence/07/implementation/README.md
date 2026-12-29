# 7.09 显式实现替换

[公开 API 验收结果](verification.json)为 **PASS**。样例是[两条独立的中继线路](../../../examples/implementation/src/pair.rsl)。A 路始终为第 8gt 上升，B 路从第 10gt 调整到第 8gt。两个新验收世界共 12 项断言通过，输入工程未改写。

## 实测过程

| 阶段 | 世界运行记录 | 结果 |
|---|---|---|
| 原始候选 | [原始报告](original/report.json) | `FAIL`。B 路第 10gt 上升，预期第 8gt |
| 修复前复现 | [重放报告](reproduce/report.json) | `FAIL`。上升沿、诊断、断言和原候选身份与原记录一致 |
| 修复后时序 | [时序报告](timing/report.json) | `PASS`。两路第 8gt 上升，7 项断言全部通过 |
| 修复后逐路激励 | [隔离报告](isolation/report.json) | `PASS`。只开 A，再只开 B，5 项断言全部通过 |

每个目录保留原始 `observations.json`、冻结 `scenario.json`、`execution.json`、`gametest.xml` 和日志。初始和后续三轮的运行号互异。运行采用本地 26.4.1 引擎、空世界和物理端口夹具。[原始候选](original/candidate.rsbp)和[修复候选](candidate/candidate.rsbp)使用同一个[目标档案](../../../examples/implementation/profiles/lab-fabric.json)。

## 改动边界

* 输入修订为 `rev-69b8c26a-99d3-3949-8b03-494eb2f56c28`，新候选修订为 `rev-d006a93a-7f33-3930-9d12-81e0f52eec61`。
* 源码副本仅替换 `src/pair.rsl` 第 29 行第 47 列的实现名，由 `Slow` 改为 `Fast`。对应的半开区间是 [893, 897)。详见[源码副本](candidate/edits.json)和[变更记录](candidate/implementation-diff.json)。
* 物理变化限定在 B 路。`(1,1,3)` 的中继延时从 2rt 改成 4rt，`(2,1,3)` 的 3rt 中继改成红石粉。A 路、端口位置与接触面、整体占用、配置和验收目标保持一致。
* [归档核对](archive-checks.json)逐字节比较输入源码、原候选、两次规格、两套复测使用的候选和配置。修复前后另外比较原输入工程的文件清单、长度和修改时间。
* [修复报告](repair.json)显示共使用 88 个工作量单位。重放花费 24gt，时序验收 24gt，隔离验收 37gt，另有 3 次编译展开。原始失败采集发生在修复任务之前。

## 拒绝路径

[边界记录](guards/)覆盖错误实例、未授权实现、无可替换实现、旧修订、改动规格、改写诊断、工作量上限和仿真额度。限制为 24gt 时，原始失败仍能在[独立世界](budget-reproduce/report.json)复现。任务随后返回 `BUDGET_EXHAUSTED`，没有把未复测的候选列为成功。输入中的实现列表只能缩小清单授权。

[另一份独立夹具](screening/pair.rsl)在建立基线前声明了两个已获准尝试的实现。重放原故障后，`Lagging` 的直线中继链估计第 12gt 才上升，要求为第 8gt，返回 `TIMING_UNSAT`。`Moved` 将 B 路输出针脚挪动一格，返回 `OUT_OF_SCOPE_CHANGE`。[筛选记录](screening/screening.json)的结果为 `NO_SATISFYING_IMPLEMENTATION`，没有发布新候选。这里的第 12gt 是静态估算，两个已拒绝实现均未进入实机复测。

初版隔离用例在第 12gt 同时检查旧输入和切换新输入，实测返回 [TEST_INPUT](first-attempt/report.json)。将夹具的切换推迟 1gt 后，从头建立新工程副本、原始失败与所有后续验收。首次试跑留在 `first-attempt/`，不计入上表的正式结果。

## 重放

在仓库根目录使用 PowerShell 7.2 或以上版本执行以下命令。脚本调用 `design_compile`、`sim_run` 和 `assistant_impl_repair`，输出独立的验证工作目录。

```powershell
./scripts/verify_implementation.ps1
./scripts/verify_implementation.ps1 -Screening
```

正式首轮使用 Java 25 直接编译本次 core、compiler、sim、tools 源文件，并用 `-Classes` 指向生成类，`-RslRoot` 指向隔离的 0.1.0 发行目录副本，以复用其本地原生引擎。请求与输出中保留了执行时的绝对工作路径，归档目录内的相对链接可直接查阅。
