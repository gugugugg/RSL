# 布局、布线和实测重布

这里保留 R501 至 R507 和 R804 的工程、复跑入口、结果及原生记录。按条款查阅可从 [coverage.json](coverage.json) 开始。

**交付 ZIP 的 A04 复验。** 从 `dist/RSL-0.1.0-v1.2-stage8.zip` 单独解压后，以 `--suite native --only river16` 新建两次原生运行。`644a3c07` 有 18 条失败，重布 `ridge.X0` 的 22 格后，`802eb167` 的 576 条断言全部通过。两次共用冻结规格 `4432d631`，64 处跨线、39 个固定格、32 个端口和 16 格机械行程保持原样。任务消耗 72,314 单位，实际推进 1,152gt。[本次结果](final/result.json) 和[原始记录](final/river16.zip) 单独归档。用 `python -B evidence/phase8-v12/routing/final/review.py dist/RSL-0.1.0-v1.2-stage8.zip .lab/a04-review` 可在新目录中[离线复判](final/review.py)。下文的规模校准、另一组阵列及完整回归保留各自原运行号。

本轮自动验收使用 `terminal-mcp` 的隔离副本，发行标记为 `v1.2-stage8`，语义修订为 `rsl-1.0-draft.2`，目标为 Minecraft Java 26.4.1。阵列故障、接收端延时与验收组均使用本包生成的候选。下文单独注明的站点、农场与旧版波形沿用原始观测。

## 复跑

从仓库根目录执行，令 `$kit` 指向解压后含 `tools/lib`、`library` 和 `examples` 的开发包。使用 JDK 25、Python 3，工作目录须为新目录。脚本为每次复跑设置独立的 `RSL_STATE_HOME` 和 `RSL_JOBS`，不更改归档工程。

```powershell
$kit = Read-Host '开发包目录'
$script = 'evidence/phase8-v12/routing/verify.py'
$run = Join-Path '.lab' ('routing-' + [guid]::NewGuid().ToString('N'))
python -B $script $kit "$run/controls" --suite controls
python -B $script $kit "$run/cost" --suite cost
python -B $script $kit "$run/sites" --suite sites
python -B $script $kit "$run/history" --suite history
python -B $script $kit "$run/waves" --suite waves
```

前四项依次复跑工程编译与增量对照、规模和预算、两个真实站点的选址、异机报告失效。最后一项解开 [原生记录](results/native.zip)，从四次阵列实测的端口读数及线路采样重新计算断言，并复算归档的成本表和任务账本。离线复判不增加实测样本数。

要重新运行 Minecraft，先按开发包说明配置引擎。下列命令使用新世界和新任务，涉及有意制造的故障。进程返回成功意味着正例与反例的结果均符合预期。共享开发机从 `lane.py` 进入已有的原生运行队列。

```powershell
python -B $script $kit "$run/native" --suite native
```

加 `--only gap channels instrument` 可单独复测隔线、模拟电平和嵌套时序。另有 `fixture`、`branch`、`guard`、`late`、`river16` 和 `river10`。每组输出有请求、原始返回值、源码、候选及运行目录，顺序见 `ledger.json`。参数与测量准备见 [verify.py](verify.py)。

## 从源码到实物

| 工程或记录 | 可查内容 |
| --- | --- |
| [policies.rsl](examples/policies.rsl) 与 [记录](results/policies.json) | 锚点、对接与传输的区别、冻结硬约束、预留绕行、逐圈扩域、加权及同一组参数下的五份非支配蓝图 |
| [drawer.rsl](examples/drawer.rsl) 与 [记录](results/nested.json) | 抽屉先偏好伸至第 4 格。父盒只允许 0 至 3 时退到 3，父层改为优先减小整机体积时选 2。局部试摆计入工作量，独立整机候选另计 |
| [实物复核](results/physical.json) 与 [AuditFan.java](AuditFan.java) | 正交旋转、实现回退、运行净空、支撑、短路、各接收端强度、零偏斜、机械推送、介质与连接器 |
| [RouteWitness.java](RouteWitness.java) | 两条前缀到同一节点，但已用空间不同。保留第二条路径使后段能通过 |
| [目标比较](results/ranking.json) | 按整机到子件比较。重复件声明次序互换后仍并列，显式 sum 和 max 决定总值或最大值。加权用各项权重乘指标再除以对应尺度 |
| [estuary.rsl](examples/estuary.rsl) 与 [增量结果](results/incremental.json) | 未改动、接收端位置、实现、连接器、现场与档案六组。每组对照全量生成的分区、端口、实体、容器、实物格、义务、待检项、占用和物理差异 |

在 `design_ir` 请求中用 `compare` 指向同阶段旧存档，返回 `comparison.scope = dependency-preview`。改变共享支路时，预览包括 `crane.send` 和后级 `relay.forward`。再向 `design_compile` 提供 `incrementalFrom`，实际重算两网，保留 `signal.send`，并在 `incremental.scope = whole-machine` 中报告复查范围、复用区段及回退原因。父蓝图始终原样保留。

[实物对照包](results/comparisons.zip) 保留 31 份蓝图及对应物理 IR。按 `frontier-build` 和 `frontier` 可分别查看编译、优化返回的 5 份实物，格数依次为 12、14、16、18、20。按 `order-weighted` 和 `order-pareto` 可查看两份候选的不同排序，`cargo-identity` 保留仅槽位、速度或净空不同的四个结果。增量对照从 `inc-parent` 开始，`inc-*`、`full-*` 和 `delta-*` 下分别有增量、全量和差异请求及返回值。`--suite controls` 会在工作目录生成同名压缩包。

## 同机选址

站点比较和异机报告失效检查使用 `release-01` 已记录的原始观测。终包读取这些报告后重算候选排序、约束与证据适用范围。

`design_optimize` 接收逐项列出的 `sites`，也可用 `site.anchors` 指定挂载点，或以 `site.anchorBounds.min` 与 `max` 定义闭区间。指定 `anchor` 时，主分区以该世界坐标挂载，`occupied` 和 `diggable` 使用世界坐标。未给挂载点时沿用机器局部坐标。运输距离为 `transportPath` 各段的曼哈顿长度。给出转角即可核对沿途阻挡，并按实物和运输路径经过的可挖格去重计数。

[东西站原始记录](../native/terminal.zip) 中的 `west01` 和 `east01` 使用同一份候选文件、试验随机种子 340、两件铜锭和 48gt 测量窗。西站漏斗被锁，交付 0 件，开挖 0 格，运输 3 格。东站交付 2 件，开挖 2 格，运输 7 格。[比较结果](results/stations.json) 保留两者的取舍。按开挖量加运输距离的一半再减交付件数乘权重，交付权重取 4 时选东站，取 1 时选西站。阻挡项排除，未知条件另列，挪动挂载点后不能沿用原测量。试验以 `blueprint` 固定待比较的候选，`pairedSites` 指定配对两侧，`plan` 和 `samples` 固定验收组及原始测量。

另有四个数值样本构成的区间算例。等权平均差为 [−4, 6]，无法判定产量胜方。结果中的 `yieldBasis` 区分手填数值与实测报告。手填数值仅用于安排试验顺序，有唯一优先项时用 `nextTrialSite` 和 `nextTrialAnchor` 指明建议试验的站点与坐标。选址前核对报告中的候选编号、档案和已给出的现场修订号及挂载位置。

用 [异机观测](../history/release-01/records.zip) 的 `NightWatch` 与 `Loaded` 核对了复用条件。随机种子 851、260gt 窗口的两份观测能够配对，绑定到 `valley.forms.Bank` 时因候选编号不同而列为待测。用 `--suite history` 可单独复跑这项。

## 实测故障与重布

通过 `design_route_repair` 指定工程、父候选和允许调整的网络。工程清单的 `[edit].networks` 也要允许对应网络。可传入工程中的 `blueprint` 路径，或用 `candidateId` 查找原件。下面的请求使用 [branch.rsl](examples/branch.rsl) 的两组断言，候选编号取该工程编译结果。

```json
{
  "project": "<工程目录>",
  "candidateId": "<编译返回的候选编号>",
  "authorizedNetworks": ["sender.send"],
  "group": {"all": [{"test": "Pulses"}, {"test": "Delivery"}]}
}
```

把请求保存为 `repair.json` 后执行 `rsl api design_route_repair '@repair.json' --json`。若已有失败报告，改用 `report` 指向原报告并省去 `group`。重布过程先复现整组故障，改动后重新运行完整验收组。

[命令行实录](results/launcher.json) 使用开发包的 `rsl.bat`，以候选编号指定 16 路阵列。预约首轮实测需要 576gt，故意只给 1gt 后返回 `BUDGET_EXHAUSTED`，没有开始运行或改线。

[运行摘要](results/native.json) 保留父子候选、规格、触发运行、改动格数、工作账本及复验结果。[原始包](results/native.zip) 含候选文件、场景、试验记录和逐格差异。阵列两轮的离线结果见 [波形复判](results/waves.json)。

`--suite waves` 还直接解码父子蓝图，按坐标比较方块、状态及所属网络，再与引擎的 `changes.tsv` 逐格核对。[实物差异](results/geometry.json) 列出全部变化。16 路的 39 个固定格和 32 个端口、10 路的 27 个固定格和 20 个端口均保持原样。两组的 16 格机械行程及外部干扰位置也未改变。

| 用例 | 原测与复验 |
| --- | --- |
| river16 | 固定段、机械避让及 64 处跨线。36 组 × 16 路共 576 条断言，局部改动 22 格，另 15 网不动。失败 18 条降至 0 条 |
| river10 | 更换通道数、尺寸和故障网。24 组 × 10 路共 240 条断言，局部改动 18 格，另 9 网不动。失败 12 条降至 0 条 |
| branch 与 prior | 原组一项失败、一项通过，改动 19 格后两项均通过。给旧报告时先复判，再重新运行原组并比对故障时刻、输入及读数。触发证据取自新运行。另一次仅给 1gt 时，复判后因首项需要 10gt 而停止，未改动任何格，见 `prior.shortBudget` |
| guard | 修复原故障后另一项失败，最终为 `RETEST_FAILED` |
| fixture | 用石块占用输入 `src` 的夹具安装格 (14,121,30)。直接运行及请求重布都返回 `FIXTURE_OVERLAP`，未启动世界，实际推进 0gt，原候选字节不变 |
| late | 工程默认入口为 `buoys.early.Sender`，本次指定 `buoys.early.ReceiverRack`。复现和重布沿用后者。近端要求 2gt，实测 4gt。调整 15 格后近端按时到达，远端也通过 |
| gap 与 channels | 相邻手工粉线在静态核验时报短路，移开后原生实测旁线为零。模拟输入按 1、7、15、0 原样传输，同时检验显式阈值转换 |
| instrument | 输入于 0gt 生效，级间依次为 2gt、6gt，8gt 到达输出。按真实事件定位到 `row=1`、`stage=1` 的末次改值，并回查自动中继的连接语句和补强原因 |

阵列的独立全量重搜是另一条可行路径。16 路全量重搜与局部修复相差 1126 格，端口一致。10 路两者一致。通用工程的增量编译与全量编译对照见上面的六组结果。

新版 `RouteLab` 将安装位置、输入计划、逐项检查和端口约束写入冻结规格。复测前核对父子候选能否沿用同一规格。旧版 04 的四次实测仅由 `RouteCheck.readHistory` 回读，单列在 [旧波形复判](results/legacy-waves.json)，不能直接用作本次重布证据。另可从仓库根目录运行 `./scripts/verify_route_repair.ps1 -Release $kit -Packaged`，用相同激励及几何条件生成新规格并分别实测两条干扰线。该脚本需配置引擎，另有一次故意限制复验预算的运行。参见[独立脚本结果](results/route-script/verification.json)与[实测记录](results/route-script/runs.zip)。

## 成本与停止原因

[机器配置](results/cost/machine.tsv)、[原始读数](results/cost/routes.csv) 和 [分组中位数](results/cost/medians.csv) 对应同一次运行。使用一个求解线程、两个可见逻辑处理器、1 GiB 堆，显式给每项 500 万工作量。平行、交织和拥塞三类分别测 4、8、16、24、32、64 路，再加瓶颈拆线和移动元件，每项独立重复三次。各阶段中位数单独计算。内存列分别记录堆采样高值和当前线程累计分配，吞吐量按总耗时中位数折算。

[原生推进速度](results/cost/native.csv) 的分母只含实测运行段。引擎准备、安装、驱动及采样时间分别列出。[停止与破坏对照](results/cost/checks.csv) 区分路径搜索停滞、时序下界矛盾和首候选前预算耗尽，并逐一去除支撑、反转方向、断线、短接及侵入机械行程。

[额度复算](results/cost/calibration.json) 按 `rsl-work-1.2.1` 汇总工作量。60 次独立布线中最高为 64 路拥塞，含 14,599 格、1,024 处跨线和 32 次拆回，消耗 11,482 单位，布线与物理检查的总耗时中位数为 92.11ms。16 路重布连同原生复现、复验和全量对照消耗 72,314 单位，其中搜索展开 65,737 单位，两轮实际推进共 1,152gt。两轮合计推进速度为 512.63gt/s，换成 10 路为 645.50gt/s。两种范围下均有余量，保留 500 万的默认工作量。另设候选数和迭代数上限时，相应计数独立检查，已计量的底层操作只扣一次。不同场地、线路拥塞和回退深度会改变求解成本。

[任务计量](results/cost/jobs.json) 保留同一根任务换入口与改策略后的余额、另一新任务、填充耗尽及暂停取消的记录。暂停等待计入总时长。同一时刻已用、在途和余额之和等于工作上限。取消与耗尽后仍可读取已完成候选、未知项和未完成范围。原生分配及结算数值另见运行摘要中的 `charges`。

跨进程切换入口、暂停、取消与恢复的编号见[四端复核](../operators/records/cross/verification.json)。[分支原始记录](../history/records/branch/report.json) 来自此前的恢复试验，预约 85gt，实际推进 53gt。[重复样本复核](../history/release-mcp/review/audit.json) 的 `statistics.sameRun` 列出两条重复引用。[施工事件](../construction/records/stage8-mcp/connections/events.json) 独立核对重连后既有授权失效和过期修订的拒绝结果。
