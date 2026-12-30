# 原生试次与逻辑参考对照

用 Python SDK 读取同一成员的原始判定和比较结果。比较使用归档里的蓝图、试次、输入策略、模型、诊断和观测，不访问当前源码。

~~~python
page = client.design_diagnose(project, run_id, view="explain",
                              section="comparison", limit=31)
summary = page["comparisonSummary"]
print(page["verdict"], summary["status"], summary["counts"])
first = summary.get("firstDifference")
if first and first.get("evidenceRef"):
    record = client.call("trace_read", project=str(project), report=run_id,
                         view="evidence", evidenceRef=first["evidenceRef"])
    print(record["trial"], record["recordKind"], record["records"])
~~~

原始判定保留在顶层 `verdict`。比较状态只描述已绑定的参考范围。`PARTIAL` 时同时看 `firstUnresolved` 和 `firstDifference`。原始事件、驱动回读和边界采样分别有引用。`gt` 可能是测试检查时刻，真实时钟变化看 `edge.gt`、`edge.phase` 和 `edge.seq`。页长和选择器不变，后续页传回首个 `pageRef` 和前一页的 `next` 作为 `offset`。

| 字段 | 来源 |
| --- | --- |
| `expected` | 测试体中冻结的独立断言 |
| `ideal` | 本候选优化前的逻辑模型按请求序列推演 |
| `candidateOnReceived` | 本候选逻辑模型按原生有效沿和实到输入推演 |
| `frozenOnReceived` | 原规格的公开行为模型按自身窗口及实到输入推演 |
| `observed` | 原生端口在原检查边界的读数 |
| `influence` | 变化位关联的逻辑节点、写入来源和物理端子。仅表示静态依赖 |

新编译的 draft.4 逻辑用例把测试、端口、契约、驱动编号和检查编号冻结在 `scenario.json#/dependencies/logicObservationPlan`。运行时各试次在 `logicObservation` 登记可见通道，原动作 `actionIndex`、实到操作 `actionSeq` 和原生 `seq` 分别记录。订阅成功只说明能采集，实际是否到达由对应的回读、事件和端口样本决定。旧档的 `observationPlan.status` 为 `NOT_RECORDED`，仍可依据固定程序、动作来源与实测回读做有证据的比较。

## 复读

`replay.py` 使用交付包内 Python SDK 和 MCP 服务。指定 JDK 25 的 `java`。原版项目应能按运行号找到成员报告，旧档从原型压缩包逐项复制所选成员的证据。输出目录保存逐页归并结果。精简记录剔除绑定本机文件版本的引用，保留实际读取到的时刻、端口与事件序号。

~~~powershell
python -B evidence/wide-v14/comparison/replay.py --kit $kit --java $java `
    --scratch .lab/wide14/comparison --project $project --reports $base $bad $image $late `
    --prototype-zip dist/RSL-v1.4-prototype-evidence.zip `
    --runs 8d44e086 c7275aef 835bd30a db4b38b3 f73fbae1 `
    --summary .lab/wide14/comparison/readback.json
~~~

### 新编译与原版采集

先运行 [脉冲用例](../pulse/replay.py)，再把两个真实运行号交给比较页。`$work` 使用新目录。

~~~powershell
python -B evidence/wide-v14/pulse/replay.py $kit $work
$runs = @(1,40) | ForEach-Object { (Get-Content "$work/trial$_.json" -Raw | ConvertFrom-Json).runId }
python -B evidence/wide-v14/comparison/replay.py --kit $kit --java $java `
    --scratch .lab/wide14/comparison/pulse09 --project "$work/project" --reports $runs `
    --summary .lab/wide14/comparison/pulse09/readback.json
~~~

[pulse-readback.json](./pulse-readback.json) 记录 k09、JDK 25 在原生引擎上串行执行的两个试次。每次推进 2080gt，两个上升沿分别在 0gt 和 800gt，检查点在 260gt 和 1060gt。两个试次均保留 PASS，比较为 MATCH，采集计划核对为 VERIFIED。

| 位宽 | 驱动数 | 时钟上升沿原生序号 | 第一次读值 | 第二次读值 |
| --- | ---: | --- | ---: | ---: |
| 1 | 7 | 2036、4446 | 1 | 0 |
| 40 | 85 | 83、527 | 1099511627775 | 0 |

两份计划都在原生引擎开始执行前写入。已按编号核对 92 次驱动的冻结动作、事件和回读，端口、时刻、原动作编号、实到操作号、事件序号一致。40 位用例实际订阅 40 个数据输入、1 个时钟、41 个驱动回读端口、41 个接收端和 40 个输出位。用例未声明独立响应协议，`responseEdges` 标为 `NOT_REQUESTED`。

### 旧档结果

[readback.json](./readback.json) 保存 k09 交付包独立读取的 9 份原生记录。按每页 31 条读完全部比较行，并经 `trace_read` 取回 51 条原始记录。9 份都早于采集计划字段，因此保留 `NOT_RECORDED`。表中的运行号为缩写，完整标识见精简记录。

| 运行 | 原判 | 复读结果 |
| --- | --- | --- |
| `d067afb1` | PASS | 213 次驱动、10 沿、31 个值检查都对应，两个模型分别完成 10 个合法沿 |
| `cd87cc6e` | FAIL | 上次一致在 3200gt。实到时钟沿在 4800gt，原生序号 96，实到操作号 65。5600gt 游标实测 2，候选两种推演都为 2，冻结模型和独立断言均为 1。10 个检查违反冻结模型 |
| `75233309` | FAIL | 17600gt 首次读到结果 28，两种模型都给出 28。独立断言要求 2，共 2 个值检查失败 |
| `8d44e086` / `c7275aef` | FAIL / PASS | 旧单时钟工程在 1488gt 输出有效边界违反契约，1504gt 的值检查也失败。修复档 49 次驱动、8 沿和 24 个值检查均对应 |
| `835bd30a` / `db4b38b3` | ERROR / PASS | 111gt 有写入建立时间违例，涉及 576gt 采样沿。仅首沿有合法实到参考值，后面 8 沿停止推演。另一档 9 沿均可推演 |
| `f72e3016` / `f73fbae1` | FAIL / FAIL | 双接收端档保留 34gt 的建立时间违例和 353gt 的实到接收事件。全局模型比较为 `PARTIAL` |

复读时 `WordStep.rsl` 第 22 行在工程中已恢复 `request & !busy & !seen & !reset`。故障档的候选源码为 `request & !busy & !reset`。两轮比较都从归档定位到游标的第 0、1 位以及第 36 行的写入关系。相同的期望和观测可在 `readback.json` 的 `cd87cc6e` 成员查看。

实到状态推演覆盖固定输入、根实例单时钟，以及通过公开端口逐位直连的单一内部实例。多时钟、缺少隐藏寄存器初态或采样条件失效时，返回可核实的边界、原时序诊断和缺项。

### 同一工程内的 V3 对照

[v3-readback.json](./v3-readback.json) 来自同一份 `examples/logic-lab` 副本。k10 执行了四场 CLI 原版试次和两场独立诊断原版试次，共推进 18,979gt。另从基线制作一份中间事件缺失的副本。k15 通过交付包的 Python SDK 与 MCP 读取这七份记录，按每页 31 行核对全部 503 行和 57 次 `trace_read`。解读时始终保留原判。

| 变更 | 原判 | 首个可证实的差异或边界 |
| --- | --- | --- |
| `Issue` 基线 | PASS | 49 次驱动、8 个沿和 24 个检查均相符 |
| 夹具交换 `request` 与 `datum` | ERROR | 准备阶段 −384gt，动作 2、事件 15 已能证实送错目标，此时两路的值都为 0。1056gt 动作 20、事件 132009 把 15 送到 `datum`，`request` 接点和样本都是 0。`firstDifference` 与 `firstArrivalDifference` 分列错接和实到电平不符 |
| 双接收端的第二次驱动提前 1gt | PASS → FAIL | 请求 342gt → 341gt，`send.beat` 在 352gt → 351gt 实到，`take.beat` 在 354gt → 353gt 实到。`take.x` 于 34gt 变化，原先留出 320gt，变体只留 319gt。值检查全过，时序检查报 `SETUP`。`receiverEdge` 保留各端实测事件和采样窗口，多接收端的全局参考为 `PARTIAL` |
| 寄存器 `last` 写入比较器改朝向 | FAIL | 仅将 `main` 局部坐标 (98,1,−3) 的比较器从 north 改成 south。冻结规格及候选模型未变。960gt 实到沿输入均一致，`held` 上一有效读数在 528gt，1008gt 起应为真而实为假，1024gt 的独立检查也失败 |
| 诊断副本缺失一个中间事件 | INCONCLUSIVE | `firstEventGap` 两侧是 1068gt 的原生序号 134381 与 134383。复判缺少初态审计，两个实到模型均未推进。8 个原始时钟事件仍可逐条读，未误报沿偏移。副本与源共用运行号，按完整报告路径隔离读取 |
| `Closed` 在请求前保持锁闭 | PASS | −384gt 时 `busy` 已拉高，96gt 请求到达，480gt 沿无回执。576gt 解锁，960gt 为下一个合规沿，970gt 首次回执，1008gt 有效采样为真。到 1536gt 请求撤回前仅有这一次回执上升沿 |

`Closed` 只改变 `Issue` 的准备阶段锁值。逐条检查 243,242 个原生事件的序号连续性，以及 8,450 个采样边界中的锁、请求和回执电平。另将当前工程中的 `take ? datum : last` 临时改成 `take ? !datum : last`，在全新 MCP 进程重读单个位接错的报告。摘要、100 行比较结果和 9 条证据读数逐项一致，随后复原源码。

#### 复现步骤

使用 JDK 25、可用的离线引擎和全新工作目录。`prepare` 从指定包复制工程。`helper` 仅编译 [ObservationFault.java](./ObservationFault.java)，用于创建独立诊断候选、夹具和缺口副本。`swap` 和 `wire` 各启动一次原生执行。`gap`、`read`、`reread` 均离线读取。

~~~powershell
$work = '.lab/wide14/comparison/new-v3'
python -B evidence/wide-v14/comparison/v3.py $nativeKit $work `
    prepare helper mail onTime late swap wire prepare-lock locked gap
python -B evidence/wide-v14/comparison/v3.py $readerKit $work read reread
python -B evidence/wide-v14/comparison/verify_v3.py $work "$work/result.json" `
    --native-kit (Split-Path $nativeKit -Leaf) --reader-kit (Split-Path $readerKit -Leaf)
~~~

### R16 原版长记录的分页

[r16-readback.json](./r16-readback.json) 收录了从 k20 解包目录直接使用 SDK 复读的 `bench.r16.Trace`。使用 JDK 25 和 `-Xmx2300m` 逐份读取，每次按 31 行翻到最后一页。下面的原判均来自原版记录，复读不启动引擎。

| 运行 | observations.json 字节 | 原判 | 比较 | 动作 | 接收沿 | 检查点 | 比较行 | 页 | 原始引用 |
| --- | ---: | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `3c5253ef` | 979,903,617 | INCONCLUSIVE | PARTIAL | 127 | 6 | 未推演 | 153 | 5 | 15 |
| `e46483c6` | 979,797,178 | PASS | MATCH | 127 | 6 | 96 | 244 | 8 | 17 |
| `6b7a1d82` | 3,059,445,247 | PASS | MATCH | 610 | 29 | 425 | 1,102 | 36 | 63 |

`receiverBinding` 记录公开需求、提供行为模型的实现、冻结验收条件和各自的标识。先校验实例路径、时钟、实现选择和义务对应关系，再沿归档 `traceData.ports.target` 逐位核对公开别名、冻结端口声明、物理位置和方向。两份完整模型档均能确认从 `clk` 到 `processor.clk` 的对应关系，合计每档 135 个端子。早期 `3c5253ef` 只有实现层带模型，公开接口未冻结该行为，比较页保留实测沿并报告 `MISSING_PUBLIC_RECEIVER_MODEL`。

两份 PASS 档均有 348 个寄存位。公开初态审计覆盖直接读出的寄存位，其余位由安装时和时间线开始时的原版存储记录核对。每个有效沿均核实 19 路输入与 115 个输出位，独立检查点包括 6 条和 29 条 `report` 指标。另从 `observations.json` 逐条读取边界采样，以总线位号重建 690 和 3,335 个输出位的读值，全部与比较页相符。两份 `report.json` 的 35 条 `metrics` 值也与对应的公开输出相符。长试次推进 177,000gt，包含 354,002 个采样边界与 1,645 条公开事件。最后一次 `commitWord` 原始读数位于 170,000gt。

长档另用 k20 加单编的 `EvidenceView` 与 `RunIndex` 对照分页开销。相同堆上限下，基线与改动后的最后一次 GC 日志时间分别为 238.282s 和 169.277s。两次归并后的整份结果逐字节相同，包括 63 个绑定本机记录版本的证据引用。比较页仅复用当前报告，逐字节确认原文，再复核依赖文件戳。另在隔离副本上分别改变报告内容并保留相同长度和修改时间、只改变 `scenario.json` 修改时间，两个旧引用都得到 `STALE_REFERENCE`，恢复后可重新读取。

复读时把 `$report` 设为具体成员的完整报告路径。每份记录使用自己的归属工程。将三份 `run-*.json` 页面归并结果传入 [verify_receiver.py](./verify_receiver.py)，即可交叉核对模型、驱动、实际翻转、检查点与指标。

~~~powershell
python -B evidence/wide-v14/comparison/replay.py --kit $readerKit --java $java `
    --project $project --reports $report --scratch $scratch `
    --summary "$scratch/readback.json"
python -B evidence/wide-v14/comparison/verify_receiver.py --reader-kit (Split-Path $readerKit -Leaf) `
    --output "$scratch/verified.json" $oldView $shortView $longView `
    --reports $oldReport $shortReport $longReport
~~~
