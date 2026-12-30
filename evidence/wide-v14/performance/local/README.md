# 局部修改与旧工程配对

按 [v1.4 接口与验收第 6 节](../../../../RSL-v1.4-接口与验收.md#performance) 计量。[预定计划](plan.json) 分别锁定两项 I2 和一项旧修订兼容负载。使用交付包的 Python SDK、MCP stdio 和 JDK 25，工具进程统一 `-Xmx6g -XX:ActiveProcessorCount=4 -Drsl.sliceSections=2`。原版服务端沿用各包自身启动参数。

## 调度

在仓库根目录使用 Python 3.10 或以上版本与 `psutil`。用解压的 v1.4 工具包路径替换 `KIT`。默认旧包取 `dist/RSL-0.1.0-v1.3`，可用 `--legacy` 指定。没有默认 JDK 25 时加 `--java` 指向 java.exe。

```powershell
$tool = 'evidence/wide-v14/performance/local/pair.py'
$kit = 'KIT'
python -B -X utf8 $tool $kit .lab/wide14/performance/local-check03 --phase check

$series = '.lab/wide14/performance/program01'
python -B -X utf8 $tool $kit $series --phase lock --task program
python -B -X utf8 $tool $kit $series --phase run
python -B -X utf8 $tool $kit $series --phase verify
python -B -X utf8 $tool $kit $series --phase score
```

- 对另两项改用 `--task million` 或 `--task legacy` 并分别指定新目录。每项锁定后始终沿用同一目录和工具包。独占测量时段，串行运行。各项可以分开安排。
- `check` 在新目录内用 512 MiB 工具堆验证并列实例的父件、完整构建与复用路径，在两版 SDK 下各编一次旧例，并读取同一旧试次副本的解释和证据。不会重编百万格或启动原版，输出不列入正式计量。
- `lock` 固定输入副本、脚本、工具清单、SDK、JDK、主机、实际顺序和参数。百万格只复制 [prepare.py](../../million/prepare.py) 已准备的 `.lab/wide14/million/project` 中的四份输入。必须是修改前的灰色混凝土版本。脚本仅写系列目录中的私有副本。
- `run` 按计划顺序执行该项的 16 个样本。只有 `legacy` 的这一阶段启动原版，需要可用的 26.4.1 离线引擎。重新执行会跳过已有样本目录，包括失败或中断，原记录不覆盖。
- `verify` 在计时外对每一对局部修改做独立正确性核验。两项 I2 都需要这一步才有完整判读。旧工程可省略。最后用 `score` 重新汇总。若受并发、外界操作或其他异常影响，在系列目录的 `disturbances.json` 留下编号与原因，如 `{"warm-1-2":"其他进程同时编译"}`。保留原始行，缺对不补抽。

## 两个局部修改

两个工程都先独立建立一个公共父件。A 从修改后的源码完整构建，P 将同一个公共父件的蓝图路径传给 `incrementalFrom`。每个样本使用独立进程和私有工程。冷态首次提交即改机。热态先在该进程和工程编译、回读未改的父源码，再在同一会话改机。暖机父件须与公共父件的修订、设计、档案和查询结果一致。两端均未构建过目标子件。每项共 25 次构建，包括 1 个公共父件、8 个暖机父件和 16 个修改件。

| 负载 | 私有输入的唯一修改 | 客户端计时终点 | 计时外核验 |
|---|---|---|---|
| `million` | 第 682,909 行位置 (182,92,12) 的 `light_gray_concrete` 换为 `light_blue_concrete` | 凭刚发布的候选编号读取 `main` 分区的 (11,5,0) 节，取出修改位置的方块与属性 | 调用 [verify.py](../../million/verify.py) 核对各对的 1,365,811 格、来源、未核验属性及唯一物理变化。保留实际展开、复用和全局复查量 |
| `program` | [Twin.rsl](../../reuse/Twin.rsl) 只把西侧实例地址 1 的程序字从 1 改成 2 | 凭候选编号回读整份小蓝图，并用规格编号重开可执行测试 | 用 [replay.py](../../reuse/replay.py) 核两端的 IR、规格、布局、时序、东西两侧逻辑和实际布线工作。重复对照也须有同一份有效物理修改 |

`readyMs` 从私有源码写入前开始，包含提交、新旧依赖检查、编译、生成索引、封存以及客户端通过新候选编号实际读到上述结果。百万格不把整份物理 IR 展开到 Python 内存。只少写文件、无非空物理差异、无实际阶段复用或未通过同方案独立核对均不能支持提速结论。I3 的扩大和回退另见[复用记录](../../reuse/README.md)。

## 旧工程的适用范围

只比较 v1.3 包内原样的 `demo.twin.Timing`，语义为 `rsl-1.0-draft.2`。A 用 v1.3，P 用指定的 v1.4，源码、锁、两条轨道、档案和用例相同。冷态首次提交编译。热态在同一进程先编译一个独立副本，随后对新副本完整编译。所有实测服务端、世界、试次均独立。

`readyMs` 从提交编译到客户端从已封存试次取得经过核验的解释。必须推进 24gt，读取 `outB` 首次上升迟到，期望 8gt、实际 10gt 的 pre 阶段、12gt 评估。随后用同一条证据引用读取五个原始样本，8gt 与 9gt 的 pre 和 post 均为 0，10gt pre 为 15。这段额外读取计入 `totalMs`。比较两端的判据、诊断、覆盖和试次观测。各自的绝对 `nativeT0` 和记录耗时单列，世界原生时间换算为相对试次起点的刻数。另列采集格式与范围，额外内部采集使本项不可比。

此项只能说明上述旧小工程的编译、原生和问题解释路径。其他旧工程、draft.4、新增采集和大规模仿真的性能需各自比较。

## 配对与留存

冷态依次 A1/A2、A/P、A2/A1、P/A，热态依次 A2/A1、P/A、A1/A2、A/P。A1、A2 均执行 A。每项每种温度预定 2 对重复对照和 2 对比较。按最近秩取 A1 与 A2 耗时绝对差的第 95 百分位为 B，本样本量下为最大值。按 A 减 P 的配对差中位数求 D，偶数取中间两项均值。逐项按 `readyMs` 判读，I2 要求 `D > B`，旧工程要求 `D ≥ −B`。另列编译、总耗时、会话耗时及各项最慢值。缺对、未核实或干扰未解释保留待验。

- `fixed/` 与 `locked.json` 存预定条件。`parent/` 存公共父件与成本。各样本下 `prepare/` 存暖机成本。每次开始先写 `started.json`，完成或失败后写 `row.json`。原始行汇入 `rows.jsonl`，按对核验存 `verification/`，分组结果存 `summary.json`。
- `sessionMs` 为初始化、暖机及本次 `totalMs` 之和，公共父件成本单列。各阶段的毫秒、MCP 请求和双向字节、预算分项、原生推进和存储分开记录。内存按 250 ms 对工具及子进程、SDK 同时采样，保留采样序列和系统可用的进程生存期峰值。采样峰值可能漏过瞬时尖峰。卷空间下降值会受到同期其他文件读写影响。
- 保存完整 `project/out/candidates`、`session/state` 和原始输出。旧工程另存 `project/out/runs`。按编号重开时需沿用该样本的 `RSL_STATE_HOME`，即 `session/state`，或传入候选与归档的实际路径。
- 旧百万格产物的四份 IR 加蓝图和档案约 1.92 GB。按 25 次构建、17 份源码副本和临时空间估计，建议预留 60 GB。实跑后看 `summary.json` 的 `retainedBytes` 和 `sampledVolumeFreeDropBytes`。
