# RSL v1.2 第二阶段开发与复核

[下载工具包](dist/RSL-0.1.0-v1.2-stage2.zip) · [动手复测](docs/stage2.md) · [逐刻浏览](evidence/phase2-v12/复核浏览.html) · [复核材料](evidence/phase2-v12/复核材料.zip) · [源码快照](evidence/phase2-v12/源码快照.zip)

[第二阶段清单](RSL-v1.2-开发任务清单.md#stage2)的 R201 至 R209 均已按阶段验收操作完成。最直接的用法是给工具一个旧组的任一成员运行号，再指定新候选。工具会找回整组、检查公开端口与场地，重新执行，并把新观测放进新目录。要核实旧报告则用 `--report`，只读取当时的观测。

设计版本为 [v1.2](RSL-总体设计方案-v1.2.md)。工具包标记 `v1.2-stage2`，模组与编译器版本保留 `0.1.0`，工程语言声明为 `1.0`，语义修订为 `rsl-1.0-draft.2`。实测组合为 Minecraft Java 26.4.1、Fabric Loader 0.20.1、Fabric API 0.170.0+26.4.1、JDK 25。新运行使用独立服务端世界。

## 一次改动，三种复测结果

[两级延时线](examples/retake/src/rack.rsl)用同一个输出做两件事。收到请求后应在指定的时刻接通，无输入时应保持安静。第一项通过 `goal()` 调用 `window()`。把最内层的返回值由 6gt 改成 8gt 后，设计号和目标档案保持一致，新修订有自己的候选和新规格。

| 对同一台新候选的操作 | 按什么时刻判 | 实测 | 上升沿测试 | 静默测试 | 整组 |
|---|---:|---:|---|---|---|
| [按原规格号重新执行](evidence/phase2-v12/records/cross/responses/cli-spec.json) | 6gt | 6gt | 通过 | 通过 | 通过 |
| [按原组第二个成员的运行号重新执行](evidence/phase2-v12/records/cross/responses/cli-run.json) | 6gt | 6gt | 通过 | 通过 | 通过 |
| [按当前修订新建同名组](evidence/phase2-v12/records/cross/responses/cli-fresh.json) | 8gt | 6gt | 早到 2gt | 通过 | 失败 |

CLI、Python SDK、MCP、Java 各执行上面三种选择，加上一次共同的初始运行，合计 [13 组、26 次独立成员执行](evidence/phase2-v12/records/cross/identity.json)。组号和每个成员的运行号均独立。每次均实际启动原生执行，再离线复算。

还用[三段线路](evidence/phase2-v12/projects/quay/src/pier.rsl)核对一个更容易出错的情况。中间那只中继器和验收函数都读取 `dwell()`。将其从 3rt 调至 4rt 后，设计号和规格号同时改变。原工程已改，仍能取回两份候选、两套判据并[交叉实测](evidence/phase2-v12/records/shared/matrix.json)。

| 所选实物 | 原判据要求 10gt | 新判据要求 12gt |
|---|---|---|
| 旧机，实测 10gt | 通过 | 早到 2gt |
| 新机，实测 12gt | 迟到 2gt | 通过 |

## 九项验收记录

| 任务 | 实现与核查 | 可复查的记录 |
|---|---|---|
| [R201](RSL-v1.2-开发任务清单.md#R201) 身份和归档 | 工程修订、档案、设计、候选、规格、成员计划、运行和部署分别关联。两桶初装共 8 颗绿宝石，测试另投 2 颗。工程包导入后按编号重取候选、整组和两个成员。施工绑定候选与方案修订，换错候选被拒。 | [初装和投料](evidence/phase2-v12/records/inputs/runs/run-b3360dfc-2b10-49c4-8ed8-3a2eb1f60c26/observations.json) · [导入](evidence/phase2-v12/records/package/import.json) · [施工](evidence/phase2-v12/records/game/deployment.json) |
| [R202](RSL-v1.2-开发任务清单.md#R202) 完整冻结 | 保存判据、传递定义、硬条件、固定位置、输入规则、场地清单和角色。两台各过一项的机器不能合并成同一角色的通过结果。事先指定两个角色、指定任一或嵌套分组时分别按原规则判。 | [冻结内容](evidence/phase2-v12/records/cross/responses/frozen.json) · [五组角色对照](evidence/phase2-v12/records/roles/roles.json) · [输入读回](evidence/phase2-v12/records/inputs/timings.json) |
| [R203](RSL-v1.2-开发任务清单.md#R203) 选取与核对 | G03 的三种选择共用一个入口。冲突、重复参数、过期修订、缺传递函数和缺少公开端口会中止。用同候选同规格的另一组替换一名成员，也无法复判或复用。 | [缺定义](evidence/phase2-v12/records/cross/responses/missing.json) · [缺端口](evidence/phase2-v12/records/history/responses/lost-port.json) · [混组](evidence/phase2-v12/records/history/responses/mixed.json) · [改写编号](evidence/phase2-v12/records/history/responses/renamed.json) |
| [R204](RSL-v1.2-开发任务清单.md#R204) 四级中间表示 | 结构、逻辑、布局、物理可分进程保存与继续。13 个随包工程及 Counter 对照直编。另将跨模块工程的源码目录移开，逐级续编，最终与直编无差异。库存、实现私有约束和实例参数各改一处，逐级检查变化及依赖。 | [14 个入口](evidence/phase2-v12/records/ir/resume.log) · [直编对照](evidence/phase2-v12/records/ir/responses/physical.json) · [12 组失效清单](evidence/phase2-v12/records/ir/invalidation.json) |
| [R205](RSL-v1.2-开发任务清单.md#R205) 硬条件 | 捕获实例、循环下标和登记时的值。公开、调用方、原验收、实现私有项分开保留。G02 从 3gt 放宽为 9gt 后两条要求同时存在，断言通过但仍有待验证条件，最终为 `INCONCLUSIVE`。 | [原生判断](evidence/phase2-v12/records/sources/responses/bound-native.json) · [固定布局](evidence/phase2-v12/records/obligations/loop.json) · [自动布局](evidence/phase2-v12/records/obligations/autoLoop.json) · [私有项替换](evidence/phase2-v12/records/obligations/private-replacement.json) |
| [R206](RSL-v1.2-开发任务清单.md#R206) 溯源与诊断 | G01 由输出端口和事件两条路径查到 `span = 4rt`，指向 `src/rack.rsl:25:40`。默认 2rt 未参与本次赋值。改名、移位后查到第 26 行的 `lastDelay = 3rt`。另给末级传入 5rt，编译和 IR 均指明定义及实际调用。 | [实参 4rt](evidence/phase2-v12/records/sources/responses/head-event.json) · [移位实参 3rt](evidence/phase2-v12/records/sources/responses/offset-port.json) · [非法实参](evidence/phase2-v12/records/sources/responses/over-ir.json) |
| [R207](RSL-v1.2-开发任务清单.md#R207) 蓝图 | 独立解码 2 个分区、5 个分节、54 格、6 个端口、7 个实体和 6 个方块实体。负坐标、稀疏意图、模板、来源、局部读取和整包一致。G18 在两代格式中都给出槽 0 移到 1。独立改动 16 类内容，核对差量。 | [格式和样本](evidence/phase2-v12/archive/README.md) · [独立读取与接口核查](evidence/phase2-v12/records/archive/replay.json) · [逐项差异](evidence/phase2-v12/records/archive/checks.json) |
| [R208](RSL-v1.2-开发任务清单.md#R208) 兼容与复用 | 分开判断可读、可编译、可复测、可部署。已用规则变化后拒用旧结论。仅放置规则变化时旧观测仍适用，部署需重查。同一组提交两次仍只有 2 个样本，换判据或声明必须新跑时可用样本数降为 0。 | [七份档案](evidence/phase2-v12/records/reuse/profiles.json) · [重复报告](evidence/phase2-v12/records/history/responses/duplicate.json) · [换规格](evidence/phase2-v12/records/history/responses/other-spec.json) |
| [R209](RSL-v1.2-开发任务清单.md#R209) 根任务预算 | 首次展开前保存限额。47 单位用尽时尚未产生首份候选，可查 8 单位准备和 39 格展开。四级续编共用一次委托。跨端续办保留已花额度、预留与结果。中断、暂停、恢复、取消、引擎未启动、模型与重试分别核对。 | [用尽后查询](evidence/phase2-v12/records/budget/exhausted-read.json) · [续编账本](evidence/phase2-v12/records/budget/ir-chain.json) · [重连](evidence/phase2-v12/records/budget/recovered.json) · [暂停和取消](evidence/phase2-v12/records/jobs/verification.json) |

## 几个容易误判的结果

**固定日程与反馈。** [调度工程](examples/dispatch/src/station.rsl)的固定日程两次都在 4gt 发出请求。反馈组分别在 `post(3)`、`post(5)` 读到就绪，于 4gt、6gt 请求启动。预留均为 15gt，实际分别推进 9gt、11gt。另一次在同刻依次请求 15、0，历史中保留两个请求及各自读回。更改[库存持有者](evidence/phase2-v12/records/inputs/responses/reject-bin.json)、[锚点](evidence/phase2-v12/records/inputs/responses/reject-marker.json)、[区域](evidence/phase2-v12/records/inputs/responses/reject-span.json)分别得到具体的固定条件诊断。

**世界与目标档案。** 从一次独立测试的世界副本冻结场地。现场规则变化时[要求重编译](evidence/phase2-v12/records/world/responses/profile.json)，换用现场档案后[原生通过](evidence/phase2-v12/records/world/responses/baseline.json)。替换区域文件和移走底本时分别列出[已变更文件](evidence/phase2-v12/records/world/responses/changed.json)与[所缺内容](evidence/phase2-v12/records/world/responses/missing.json)。没有底本时仍能[重判旧观测](evidence/phase2-v12/records/world/responses/history.json)。

**修复与预算。** 双路延时线另加静默项，按失败成员编号取回整组。助手关闭模型，先复现再只改获准的 `b.tail`，从 3rt 调至 2rt。首次、复现、修复各推进 37gt，共 [111gt](evidence/phase2-v12/records/assistant/after.json)。[另一笔 96gt 的额度](evidence/phase2-v12/records/cross/meter.json)支持两次 48gt 复测，再次请求被[明确拒绝](evidence/phase2-v12/records/cross/jobs/no-extra-ticks.json)。批次和改线助手各做两次启动失败对照，均能收回未启动预留。任务层的 `SUCCEEDED` 表示处理已完成，实际判定看 `outcome`、`result.status` 和未完成项。模型扣费、重试和未结算预留的[独立对照](evidence/phase2-v12/records/supplementary/summary.json)使用本地模拟接口和构造的读数。

**复测与部署。** 把修复工程导入空个人库，重编译实物差异为零。独立世界得到 50 个采样、16 个事件，两路均在 [8gt 接通](evidence/phase2-v12/records/portable/comparison.json)。施工检查使用 Fabric [服务端 GameTest](evidence/phase2-v12/records/game/gametest.xml)模拟玩家，核对两步施工、方案修订、[24 项接口检查](evidence/phase2-v12/records/game/bridge.json)及[档案和场地变化](evidence/phase2-v12/records/game/site.json)。本次未做真人联机和客户端投影视觉验收。

## 复验口径与范围

- [96 份第二阶段报告](evidence/phase2-v12/records/replay.json)在空状态目录复算一致。75 份单次结果包含 54 通过、17 失败、2 输入错误、1 结论不足、1 仅测量。另有 21 份聚合报告，13 通过、8 失败。组内成员只计一次。两次错误来自[主动更改输入的批次与分支](evidence/phase2-v12/records/jobs/verification.json)，保留了原来的高电平前提。
- [第一阶段原有 56 份报告](evidence/phase2-v12/records/legacy/verification.json)复判一致，3 份改写结论的副本被拒。历史复判没有启动新世界。
- [源码增量核对](evidence/phase2-v12/records/changes.json)覆盖五个模块的 201 个 Java 文件。相对第一阶段快照改动 75 个，含新增 21 个。按案例名、路径和关键数值筛出的两处涉及档位诊断和矿车规则。另用独立模块、变动端口、负坐标、反序阵列、不同档案、断开源码后的四级续编交叉核对。本轮所检路径未发现依赖示例名或固定答案的实现。
- [发行包检查](evidence/phase2-v12/records/release/verification.json)覆盖 118 个文件、62 条内部链接、13 个示例工程、41 个 MCP 工具的枚举和双路故障、修复预览。[独立重建](evidence/phase2-v12/records/release/rebuild.json)逐文件比对发行内容。工具包不包含 Minecraft 本体或世界存档。

本阶段交付了约束和失效依赖的记录、查询及复核入口。通用延迟边沿配对见 [R405](RSL-v1.2-开发任务清单.md#R405)。多条上游路径无法唯一确定时保留未知来源。四级表示能继续现有后端支持的工程，第三阶段的通用变换、装配和逻辑综合仍按[后续清单](RSL-v1.2-开发任务清单.md#stage3)推进。

## 源码入口

- [验收选择与角色](rsl-tools/src/main/java/dev/rsl/tools/Acceptance.java)、[场景契约](rsl-core/src/main/java/dev/rsl/core/Scenario.java)、[运行与报告](rsl-tools/src/main/java/dev/rsl/tools/Simulations.java)。
- [四级编译](rsl-compiler/src/main/java/dev/rsl/compiler/IrPipeline.java)、[依赖失效](rsl-compiler/src/main/java/dev/rsl/compiler/IrDiff.java)、[硬条件](rsl-core/src/main/java/dev/rsl/core/Obligations.java)、[位置与事件](rsl-sim/src/main/java/dev/rsl/sim/SourceIndex.java)。
- [蓝图读写](rsl-core/src/main/java/dev/rsl/core/BlueprintIO.java)、[物理与来源差异](rsl-core/src/main/java/dev/rsl/core/BlueprintDiff.java)、[兼容和复用](rsl-tools/src/main/java/dev/rsl/tools/CompatibilityTools.java)、[根账本](rsl-tools/src/main/java/dev/rsl/bridge/JobLedger.java)。

原始记录、脚本和各自的前置条件见[复核指南](evidence/phase2-v12/README.md)。
