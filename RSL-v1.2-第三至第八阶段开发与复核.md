# RSL v1.2 第三至第八阶段开发与复核

[工具包](dist/RSL-0.1.0-v1.2-stage8.zip) · [从零接入 MCP](docs/mcp.md) · [源码快照](evidence/phase8-v12/源码快照.zip) · [复核材料](evidence/phase8-v12/复核材料.zip) · [机器可读汇总](evidence/phase8-v12/verification.json)

## 这次交付了什么

本轮完成第三至第八阶段共 66 项开发，连同第一、二阶段的 20 项，共核对 [86 项任务](evidence/phase8-v12/任务复核.md)及 [253 条设计要求](evidence/phase8-v12/条款对照.md)。每条列出实际核对的条件和可回看的材料。不同状态的样本数见[验收记录总表](evidence/phase8-v12/README.md)。

用户在外部客户端编写或修改 RSL，调用 MCP 选择工程、编译候选、启动试验和查看结果。客户端自行决定是否使用模型。RSL 不接入模型服务，不处理密钥、推理或向量检索。游戏内提供世界投影、选格、上游定位和获准的施工操作，无内置操作面板。命令行、Java 和 Python 接口使用相同的执行逻辑。

交付版本为 `0.1.0 / v1.2-stage8`，语义修订 `rsl-1.0-draft.2`，目标为 Minecraft Java 26.4.1、Fabric Loader 0.20.1、Fabric API 0.170.0+26.4.1、JDK 25。工具包可直接做静态编译、查看记录和离线复判。启动新世界需要[准备对应的游戏引擎](docs/engine.md)。

| 阶段 | 数量 | 可直接复查的结果 |
|---|---:|---|
| 3　六体、装配、逻辑综合 | 14 | [空间、姿态、挂载与封装](evidence/phase8-v12/space/MCP-复验.md) · [组合逻辑、时序逻辑、存储和传输](evidence/phase8-v12/logic/说明.md) |
| 4　原生运行、证据与调试 | 15 | [动作、等待、条件与激励](evidence/phase8-v12/native/说明.md) · [时序窗口](evidence/phase8-v12/timing/README.md) · [物品、实体、农场与分支](evidence/phase8-v12/history/README.md) |
| 5　布局、布线与优化 | 7 | [三维布线、实测重布和工作量](evidence/phase8-v12/routing/README.md) |
| 6　世界投影、施工与恢复 | 9 | [游戏客户端实测](evidence/phase8-v12/operators/records/projection/verification.json) · [材料、权限、断线对账与原版运行](evidence/phase8-v12/construction/README.md) |
| 7　外部 MCP、标准库与交换 | 10 | [工具与任务](evidence/phase8-v12/operators/README.md) · [标准库、依赖、NBT 与 Litematic](evidence/phase8-v12/exchange/README.md) |
| 8　联合验收与独立复核 | 11 | [代表任务](RSL-总体设计方案-v1.2.md#acceptance) · [独立工程](evidence/phase8-v12/independent/README.md) · [发行包检查](evidence/phase8-v12/operators/records/release/verification.json) |

## 一个可直接验证的例子

工具包根目录提供故障和修订两份[双路延时线](examples/twin/src/twin.rsl)。用外部客户端连接 `rsl.bat mcp`。按[连接示例](docs/mcp.md)发送请求即可在新世界完成相同的复现、诊断和修订。只查已保存的实测时，在工具包根目录运行以下命令。

```powershell
.\rsl.bat test --blueprint preview/twin-pass.rsbp --report preview/twin-pass.rsbp.files/report.json
.\rsl.bat diff preview/twin-fail.rsbp preview/twin-pass.rsbp --json
```

原机 A 路第 8 刻上升，B 路第 10 刻才上升。将测试辅助函数改成 10 刻，再按旧规格复测，B 路仍然失败。另一次游戏客户端核对中，在投影里选择 `(3,81,2)` 的红石粉，向上游找到 `(2,81,2)` 的中继器。MCP 返回的源位置是 `src/twin.rsl` 第 27 行的 `b.tail`。把这一处从 3rt 改成 2rt，原规格下两路都在第 8 刻上升。[四次原生试验](evidence/phase8-v12/portable/verification.json)和[文档示例的五次新运行](evidence/phase8-v12/operators/records/tutorial/verification.json)分开保留。

![在游戏世界中定位上游中继器](evidence/phase8-v12/operators/records/projection/projection-upstream.png)

## 代表验收和变体

| 项目 | 观察结果 |
|---|---|
| A01　语言与空间 | [175 项编译检查](evidence/phase8-v12/space/MCP-复验.md)包含 78 个合法输入和 97 个应拒绝输入。96 种姿态共 384 格往返，平移挂载保留局部坐标。7 个原生场景有 6 项通过，故意放错现场的 1 项保留安装错误。 |
| A02　规格隔离 | 除了延时线，另将两份候选和两份规格做[四次交叉实测](evidence/phase8-v12/operators/records/shared/matrix.json)，两组匹配通过，另两组失败。 |
| A03　逻辑与状态 | [正式包的 10 项逻辑复跑](evidence/phase8-v12/logic/final/说明.md)按实际激励核对。将 `01` 误接为 `10` 即使输出相同也报输入错误。计数器核对同步复位、保持、7 到 8 的稳定窗口和 15 回绕。接收端建立时间不足能检出。 |
| A04　三维重布 | [16 路](evidence/phase8-v12/routing/final/result.json)和 [10 路](evidence/phase8-v12/routing/results/native.json)分别有 18/576、12/240 项断言失败。改动 22、18 格后，同一规格重测均降为 0 项失败。16 路复测保留 39 个固定格、32 个端口、16 个行程格和 64 个跨线位置。另看[物理差异](evidence/phase8-v12/routing/results/geometry.json)与[增量和全量对照](evidence/phase8-v12/routing/results/comparisons.zip)。 |
| A05　物流与农场 | [满程投料](evidence/phase8-v12/history/final/controlled.json)旧 16 件、新 8 件，入箱 24 件，净增 8 件，新货送达 8 件。截短时只运出 8 件，新货送达范围为 0 至 8 件。两次自然试验各观察 1,800gt，均有参与记录且零产，保留为测量。 |
| A06　恢复与跨维度 | [恢复与改输入分支](evidence/phase8-v12/history/final/recovery.json)达到 L3，缺计划刻时降为 L2。两维度用相同坐标建门，重载后[红石粉 5 件与石英 7 件](evidence/phase8-v12/history/release-mcp/portal.json)均于第 384 刻按原 UUID 到达。 |
| A07　施工 | [八组联测](evidence/phase8-v12/construction/records/stage8-mcp/index.json)包含两名协议玩家协作、撤权、换计划及五种中断。独立进程重启后对账，核对重复扣料与落块。背包取 4 件和 3 件的记录属于同一玩家两个槽，双人分区施工另有记录。 |
| A08　原版独立运行 | [半加器与计数器存档](evidence/phase8-v12/construction/records/stage8-mcp/vanilla)用无 RSL 的原版服务端加载。自动执行 56 次拨杆，162 项检查通过。三个区块重载前后 427 格状态一致。 |
| A09　MCP 与 RSL 操作 | [夜航信号](evidence/phase8-v12/operators/records/stdio/verification.json)只改变一个拉杆参数。另用[盐场](evidence/phase8-v12/independent/supplement/README.md)验证同条件样本不能互相替代，修订后必须重跑整组。[交叉条件](evidence/phase8-v12/operators/records/groups/verification.json)中修好一项却破坏另一项时，整体仍失败。 |
| A10　本地复用 | [七路联锁的跨系统复测](evidence/phase8-v12/exchange/linux/verification.json)在同机隔离 Linux 虚拟机完成，未挂载宿主目录，网卡关闭。重编 56 格无物理差异，两次新试验各自的 92 个采样和 15 项相对事件均与 Windows 原件相符。两种[外部格式](evidence/phase8-v12/exchange/terminal/exchange.json)分别读回 28 格、两份库存和两辆矿车，分别列出两个预留空间的损失。 |

## 四项校准

| 校准对象 | 结果与使用范围 |
|---|---|
| 探针 | [五种放置](evidence/phase8-v12/operators/records/calibration/comparison.json)分别在参考世界、运行器中开关探针，共 20 次。每次核对 50 个边界、4 次驱动。各项比较未见差异。关闭探针后只能比较两侧都可见的状态。 |
| 恢复 | [含中继器计划刻、实体和库存的现场](evidence/phase8-v12/history/final/recovery.json)从同一边界恢复和分支。原样恢复检查事件顺序，改输入后另算机器判定。状态不完整时降低可复现等级。 |
| 玩家参与 | [客户端实连、虚拟玩家、仅加载区块](evidence/phase8-v12/history/checks/arms9.json)分别记录 260、260、0 个实际参与刻。三组均零产。这能核对参与条件，无法据此推断平均产量。 |
| 布线和推进 | [工作量校准](evidence/phase8-v12/routing/results/cost/calibration.json)包含 60 次布线。64 路拥塞例含 14,599 格、1,024 处跨线，消耗 11,482 单位。16 路重布和复核消耗 72,314 单位，其中两轮原生推进 1,152gt。默认 5,000,000 单位在这些输入下有余量。[测量条件与耗时](evidence/phase8-v12/routing/README.md)列明设备、内存、阶段和采样口径。 |

## 如何排查样例特化

- 源码里可以找到 `TwinDelay` 和 `b.tail` 两个字符串。前者用于[客户端测试](rsl-fabric/src/client/java/dev/rsl/build/BuildTest.java)的一条断言，后者用于[MCP 参数示例](rsl-tools/src/main/java/dev/rsl/bridge/Tools.java)。[夜航信号](evidence/phase8-v12/operators/records/stdio/src/night.rsl)和[盐场](evidence/phase8-v12/independent/supplement/seal/src/gantry.rsl)实际修复的是 `berth.armed` 和 `chute.dwell`，都从所选报告定位。
- [逻辑综合器](rsl-compiler/src/main/java/dev/rsl/logic/Synthesizer.java)根据布尔端口、输入关系及异或和与运算识别半加器结构。对不匹配的逻辑另有通用门阵列实现。[85 项编译对照](evidence/phase8-v12/operators/records/release/logic-static.json)覆盖非标准位宽、协议和连线。对照历史输出，仅 `Insufficient` 的说明文字中六项时序参数的排列发生变化，值和定位相同。
- [阵列样件](rsl-compiler/src/main/java/dev/rsl/route/RouteBlueprint.java)保留固定 16 路的复现入口。[普通工程展开](rsl-compiler/src/main/java/dev/rsl/compiler/Expansion.java)从声明读取路数、间距、留空和延迟。实测有 10 路与 16 路，成本试验另覆盖 4 至 64 路。在两路都必验的工程里，修订若引发另一条线路故障，原组仍判失败。

在两份独立工程中，双泊位用原规格得到 14/16gt。即使修改辅助函数，迟到仍会重现，只改故障段后两路均为 14gt。盐场用三份必需样本检验整组通过条件。两工程共 19 份原生观测，使用正式包的 MCP [逐份复判](evidence/phase8-v12/independent/final/verification.json)，12 份通过、7 份故障与反例均与初测判定相符。

## 如何核对交付物

- 正式 ZIP 含 135 个文件。独立解压源码后用 Gradle 9.8.2、Java 25.0.2 离线重建，再生成工具包。[逐文件比对](evidence/phase8-v12/operators/records/release/rebuild.json)无差异。[发行检查](evidence/phase8-v12/operators/records/release/scan.json)覆盖 815 个类和 83 份文本材料。14 个示例工程均完成静态编译，MCP 列出 54 个工具。
- 同名构建在开发期间有多个副本。正式包记作 `terminal-rsl`。前一联测包 `terminal-mcp` 与它的[文件比较](evidence/phase8-v12/operators/records/release/package-comparison.json)显示，运行代码只有 `RslApi` 和 `PatchPlan` 两个类不同，涉及越权和候选不符时的诊断。其余变更为两份文档和清单。更早的 `release-01` 是历史对照。各项记录保留实际采集版本、原始运行号和另行复判的结果。
- 对局部反例，样件的 `FAIL`、`ERROR` 或 `INCONCLUSIVE` 可恰好是应有结果。查阅时先看测试目标，再看实测。[独立工程](evidence/phase8-v12/independent/README.md)另换了源码结构、入口、参数、坐标和验收要求。含外部模组的[物品上限变更](evidence/phase8-v12/operators/records/profiles/verification.json)会要求重编，未知方块规则使整机结论仍为证据不足。
- 本轮游戏操作由游戏客户端自动测试、协议玩家和服务端夹具执行，真人参与数为 0。客户端实连接入与虚拟玩家分别记录。断开后可以按编号取回已落盘结果，执行进程退出时的在途任务会标记为 [INTERRUPTED](evidence/phase8-v12/operators/records/cross/verification.json)。
