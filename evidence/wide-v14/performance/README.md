# P0 首次值错误的配对计量

按 [v1.4 接口与验收第 6 节](../../../RSL-v1.4-接口与验收.md#performance) 和 [v1.3 配对规则](../../../RSL-v1.3-接口与验收.md) 执行。局部修改和旧工程的配对入口见[独立说明](local/README.md)。两条路径都用同一个 v1.4 工具包的 Python SDK、MCP 标准输入输出、同一目标档案和同一错误源码。判据与次序在 [plan.json](plan.json) 固定。

## 先固定要找的错误

| 工程与改动 | 试次 | 沿序号 | 计划检查序号 | 时间与阶段 | 目标 | 期望 | 错误值 | 完整推进 |
|---|---|---:|---:|---|---|---|---|---:|
| [WordStep](../../prototype-v14/logic/src/WordStep.rsl) 删去 ` & !seen` | `Issue/default` | 2 | 6 | 5,600gt post | `dut.cursor` | 1 | 2 | 25,200gt |
| [StampGate](StampGate.rsl) 删去 ` & !admitted` | `HoldLabel/default` | 4 | 9 | 3,296gt post | `dut.seal` | true | false | 5,888gt |

均为 `trialIndex=0`、`stage=timeline`，序号从零开始。第一个场景在持续请求时重复前进。新写的第二个场景在空位重新开放后受理标签，保持受理时应忽略后续标签变化。它只用两个布尔状态，七个时钟沿、十四个检查，单独设计了激励和间隔。

每次先准备一份独立、未编译的正确源码，再开始计时并写入故障修订。两端都用故障修订里的同一份原测试和不变的期望重新冻结，完整构建，不沿用历史候选或增量父件。V1 中另行要求的原规格复验与恢复对照见正确性验收。这里只配对首次取得同一组值的成本。

## 运行

从仓库根目录运行。用带 Python SDK 的解压工具目录替换 `KIT`，使用 JDK 25、Python 3.10 以上版本和 `psutil`。若默认 JDK 不可用，传 `--java` 指定 java.exe。原生阶段需要工具包可用的 26.4.1 离线引擎。沿用已配置的 `RSL_ENGINE_HOME`，本机也可用包内解析器。用新目录区分轻量检查和正式测量。

```powershell
$kit = 'KIT'
$script = 'evidence/wide-v14/performance/run.py'
$series = '.lab/wide14/performance/p01'
python -B -X utf8 $script $kit .lab/wide14/performance/check03 --phase check --t02 .lab/wide14/t02
python -B -X utf8 $script $kit $series --phase lock
python -B -X utf8 $script $kit $series --phase run
python -B -X utf8 $script $kit $series --phase score
```

1. `check` 用 512 MB 工具堆通过实际 SDK 预演新工程的正常与故障两版。可省去 `--t02`。指定时另读已有 WordStep 预演和[原生回读](../comparison/readback.json)，核对同一成员、故障源码和首错。该步不启动原版，数据不计入正式样本。
2. `lock` 创建新系列并冻结脚本、输入、档案、SDK、包清单、JDK 和环境。正式工具堆上限 6 GiB，工具进程使用 6 个逻辑处理器，原生服务端使用包内参数。运行时复核锁定值。保持同一台机器、电源模式和并发条件，避免同时运行其他重负载。
3. 只有 `run` 做物理构建并启动原生服务端。默认先 WordStep，后 StampGate。需要分开调度时，给这一条加 `--workload word` 或 `--workload stamp`，每种负载各执行一次。一个负载的冷、热区段连续运行。已有的样本目录不会覆盖或补抽。终止后找不到原热会话时，后续热样本记为缺失。
4. `score` 可随时重算已有记录。若中途有可确认干扰，把样本编号和原因记在系列目录的 `disturbances.json`，例如 `{"word-warm-2-1":"与另一项构建重叠"}`，再重算。保留原行。长尾原因未解释、证据不全、工作内容变化或缺对时保持待验或不可比。

## 每次支付的时间与工作

对照 A 依次写入修订、读取工程、编译、提交原生运行、等候封存、读取成员、核验首错。预演 P 在读取工程后加入 `logic_preview` 及 `job_result(view="logic")`，随即沿用同一根任务、原预算和修订做完整原生复验。两端的原生值均来自 `design_diagnose(view="explain",section="comparison")` 的封存观测。比较页会同时建立参考值，全部花费计入该端。页长为 1，用摘要中的 `firstMismatch` 或 `firstDifference` 取真正的首错，不把第一页首行当成首错。发生更早激励、到达、时序偏差，或无法配对、观测与模型分离、覆盖缺口、首错字段不同，均不计为同一事实。

- `firstMs` 从修改源码之前计到客户端已解码并选出试次、沿、计划序号、阶段、时间、目标、期望、错误值。A 的首错在完整原生后取得，P 的首错在预演后取得。
- `nativeMs` 为完整物理构建到取得原生比较页的时间。`totalMs` 从提交修订计到完整复验结束。`firstIncludingStartupMs`、`endToEndMs` 另加本次新工具进程及 MCP 初始化成本。工程准备、记账后的结果整理与落盘不计入修订时间。
- `stages` 分列耗时和字节。上行按 SDK UTF-8 实际换行计数，下行按管道原始字节计数，含 JSON-RPC、轮询、文字与结构化双份响应。`requestBytes` 和 `responseBytes` 为全程，`firstRequestBytes` 和 `firstResponseBytes` 截止首错。初始化流量在 `startup` 单列。
- `budget` 按同一账本相邻阶段余额差列出预演、编译、模拟实际工作量及分项。`advancedGt` 单列原生推进，和服务端耗时、工具等待时间分开。另列候选、观测及历史文件字节。
- `memory.json` 按 250 ms 间隔采集工具、全部子进程、Python SDK 的工作集和卷可用空间。首错前与全程分别列工具进程树、SDK 和两者同时采样的峰值。采样可能漏过短峰，共享页可能重复计入。Windows 的进程生存期工作集峰值另列，热进程的生存期可跨样本。服务端堆值与进程工作集分开。

## 事前次序与判定

每个负载使用 8 个全新工具进程测冷态，在最后一个冷态 A 的已热工具进程中继续 8 次热态。冷热仅指工具会话。每个样本都有独立工程、根任务、候选、原生 JVM、世界与新试次，不清操作系统文件缓存。

| 条件 | 第 1 对 | 第 2 对 | 第 3 对 | 第 4 对 |
|---|---|---|---|---|
| 冷 | A1、A2 | A、P | A2、A1 | P、A |
| 热 | A2、A1 | P、A | A1、A2 | A、P |

A1、A2 都执行 A。每个负载、每种温度预定 2 对重复对照和 2 对实际比较，四组共 32 次完整原生。原生成本较高，采用能覆盖两种先后次序的最少对数。小样本下最近秩 95 分位即两对绝对差的最大值。逐组计算 `B = p95(|A1−A2|)` 和 `D = median(A−P)`，偶数取中间两项的均值。各组首次值错误均须 `D > B`。同时列每对完整复验、总耗时的差和最慢值，负差代表新增代价。不能用某组的收益覆盖另一组。原生如期报告 `FAIL` 且各项可比时，样本测量状态为 `OK`。

v1.3 缺少本次 draft.4 语义及预演路径，不能把无法执行的一侧记为无限慢。本组只检验同一 v1.4 包内两条用户路径。旧工程的跨版本比较需双方支持同一语义、相同输入和档案、相同原生工作、观测与目标事实，独立锁定配对，另按逐项 `D ≥ −B` 评估。

## 留存与回读

- `fixed/`、`locked.json`、`rows.jsonl` 和 `summary.json` 保存预先固定的输入与条件、全部完成或出错的原始行、组内每对差值与判定。每次开始先留 `arms/<编号>/started.json`，非正常终止可从中查到中断。
- 每个样本保留 `requests.json`、`row.json`、预演页、编译摘要、原生回执及比较页。完整任务请求、编译结果与预算在 `sessions/<会话>/state/jobs/<根任务>/`。编译大响应不再另存重复副本。
- 重开编号需沿用样本对应的 `RSL_STATE_HOME`，即 `sessions/<会话>/state`。保存该样本整个 `project/`，包括 `out/candidates/` 和 `out/runs/<runId>/`。从 `comparison.json` 中取 `runId` 与 `firstDifference`，用同一工程和成员通过 SDK 重开比较页或[回读引用](../comparison/README.md)。只保留摘要无法重判。原始请求与环境可能带本机路径，留在本机。
- 历史 t02 故障件的候选目录约 367 MB、原生归档约 163 MB、相关账本约 83 MB。按 16 次 WordStep 约 10 GB 起算，再加新工程与临时世界，建议本机预留 20–30 GB。该值是容量估算。实跑后查 `summary.json` 中的 `retainedBytes` 和 `sampledVolumeFreeDropBytes`。前者为测量目录文件的逻辑大小，后者用锁定时卷可用空间减采样期间最低可用空间，可能受其他任务读写影响。
