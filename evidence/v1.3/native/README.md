# 物流原生复核

五个工程使用 Java 版 26.4.1、Fabric、`rsl-1.0-draft.3`，经发行包 Python SDK 的 MCP 调用编译并在独立 GameTest 世界执行。`kit05` 用一次命令串行复跑全部五组。与早期原件逐组核对，输入文件、设计、档案、规格、计划及预期原判一致。候选和运行号各自独立，完整标识见各组的 `summary.json`。

## kit05 原生复测

| 工程 | 原判与报告 | 容器实例 / 槽数 | 物品事件 / 操作 | 槽位引用 | 漏斗路径 / 实际搬运件次 |
| --- | --- | ---: | ---: | ---: | ---: |
| [换桶与仓库](kit05/facility/history.json) | [PASS](kit05/facility/summary.json) | 13 / 145 | 53 / 722 | 59 | 6 / 7 |
| [持续供电](kit05/routes/history.json) | [FAIL](kit05/routes/summary.json) | 29 / 431 | 25 / 296 | 39 | 16 / 15 |
| [三刻脉冲](kit05/pulse/history.json) | [PASS](kit05/pulse/summary.json) | 29 / 431 | 27 / 302 | 43 | 17 / 17 |
| [卸载与重载](kit05/transfer/history.json) | [PASS](kit05/transfer/summary.json) | 2 / 32 | 1 / 6 | 1 | 1 / 0 |
| [玩家与部分合堆](kit05/actors/history.json) | [PASS](kit05/actors/summary.json) | 3 / 39 | 12 / 9 | 8 | 0 / 0 |

五场合计核对 76 个物理容器实例、1078 个槽位。物品事件中涉及容器的 150 个端点均处于对应实例的观测期与槽位范围内。漏斗推送、抽取及拾取累计 39 件次，逐条按两端实例及物理槽与 `transport.paths[].transfers` 对上。同一件物品经过不同位置会产生多次搬运。仓库六笔取货均成功，玩家三笔请求仅一笔成功。两条缺口均来自区块卸载。

仓库中，装满的接收者在 228 刻内明确拒绝 228 次。另一条路径发生 447 次未找到接收者的调用，等待覆盖 228 刻，拒绝数为零。持续供电与脉冲两次各观察到三个子体、四次结算、两次空掉落。持续供电对照仍仅有末桶空桶数量这一项失败。

`kit05` 的动作保存在 `operationGroups`。每组共用相同的 `payload`，`occurrences` 逐次保留 `[gt, seq, operation]`。用 [verify.py](verify.py) 的 `restore` 还原并按 `seq` 排序，能与原件中的 `operations` 逐条核对。早期原件沿用其原生字段与运行号。

## 工程输入与早期原件

前四组使用整合包 `kit02`，玩家与部分合堆使用 `kit04`。

| 工程与原判 | 可核对的事实 |
| --- | --- |
| [换桶与仓库](facility/src/station.rsl) · [PASS](facility/summary.json) | 水桶放水、回收各一次。石墙阻挡放水后，原桶按游戏回退动作弹出。另一个发射器九槽都装有两只空桶，选中的一槽减一，装水后的桶作为物品实体弹出。投掷器向木桶送入铜锭。第 8 刻夹具从同一槽取走六张纸，漏斗随后逐件补回。 |
| [持续供电](routes/src/paths.rsl) · [FAIL](routes/summary.json) | 对照故意要求末桶得到一只空桶。放水成功，下方漏斗持续锁定，末桶实读为零。七条检查中这一条失败。 |
| [三刻脉冲](pulse/src/paths.rsl) · [PASS](pulse/summary.json) | 相同设计，脚本多一次断电，规格独立。第 4 刻槽 8 换成空桶（序号 47），同刻下方漏斗抽到槽 0（49），第 5 至 11 刻冷却，第 12 刻送至末桶（71）。两种供电下，双箱另一半物理槽 16 均送出四枚金锭。 |
| [卸载与重载](transfer/src/suspension.rsl) · [PASS](transfer/summary.json) | 第 6 到 11 刻的[两条缺口](transfer/history.json)分别标记漏斗与接收者 `HOLDER_UNLOADED`。重载后仍有九枚紫水晶碎片，全程只有一笔九件期初库存。 |
| [玩家与部分合堆](actors/src/visitors.rsl) · [PASS](actors/summary.json) | 服务端虚拟玩家取走一张命名纸，同一槽的纸由两张增至三张。旁观者取货和再次取空槽都没有搬动物品。木炭实耗一件。空桶前方无水源，收水失败，原桶弹出。两堆同组件沙砾由 54 和 15 变为 64 和 5。 |

[仓库动作](facility/history.json)还记录了接收者已满、供电锁定、输送冷却、地面三张纸仅接收一张的余量，以及三个金锭与两个同组件金锭合堆、四个改名金锭保持独立的事实。漏斗原生布尔回值 `returned` 可以为假而 `accepted` 大于零。等待原因来自实际尝试、接收面、选槽与回读。`NO_RECEIVER` 只表示原生调用未取得接收者。`RECEIVER_REJECTED` 需有接收面已满或实际送入的物品被退回的证据。

[持续供电历史](routes/history.json)和[脉冲历史](pulse/history.json)还记录了熔炉燃料槽的熔岩桶转空桶。湿海绵烧成海绵时，空桶转水桶是同次操作的第二笔转换。向熔炉侧面投放粗铁的尝试保留原物。人工加入的史莱姆有独立亲子事实。两次分别观察到四个与三个子体，五次和四次死亡结算中分别有三次和两次空掉落。不同运行间子体数、掉落、随机选槽和实体标识可变。

## 玩家槽位的回读与差量

在 [`kit02` 的短试验](actors/player-components-before.json)中，断言全部通过，但 `setPlayerSlot` 把自定义名称写到了栈顶层，原生背包实读为两张普通纸。取出的命名纸进入另一槽。修正编译分支后，[中间试验](actors/player-components-empty.json)发现普通火把被多写了空组件表，回读检查报 `PLAYER_READBACK`。最终修正对非空组件保留完整映射，对空表沿用原生省略形式。

[最终的 88 刻试验](actors/history.json)在同一工程中同时核对命名纸、堆叠上限 12 的红石粉和普通火把。序号 18 是唯一成功取货的物品移动，19、21、23 分别为 `TRANSFERRED`、`UNREACHABLE` 和 `EMPTY` 三次操作的结果。第 44 刻，序号 34、35 记录了堆叠上限 80 的两堆沙砾实际并入十件，随后三次尝试都未再移动。两颗绿宝石到期末仍在地面，未观测到自动拾取。[原修订对照](actors/player-components-legacy.json)用相同的 88 刻脚本和 draft.2 锁复跑，保留旧版实读与原判。

## 逐项复核

- 在 `history.json` 查 `events` 的输入、输出和库存变动，查 `operations` 的实际尝试、等待与回读，查 `facts` 的实体关系与结算。同一试次内按 `operation` 关联，按 `step` 读取内部顺序。增加库存、扣减库存及转换只记入物品事件一次。盘点和动作回读提供核对依据。
- `seq` 对应源记录 `observations.json` 的 `trials[trialIndex].events[seq - 1]`。容器按 `containerInstances` 里的维度、分区、世界位置、实例号和实际槽位辨认。换桶输入的 `fromAfter` 表示原物剩余，产物另有 `toBefore` 与 `toAfter`。连续且未实际发起推送的等价状态以闭区间 `gt..throughGt` 和样本数记录。实际拒绝逐次保留。
- 五个项目的历史仅略去 `motion` 和 `snapshots`。摘要保留源断言结果、诊断、驱动、注入、请求、玩家回读、区块命令及断言求值边界的空间读数。可用[归属复判](../flow/README.md)继续检查首达、歧义和等待。
- [首包综合塔配对索引](tower.json)来自[农场实测](../farm/README.md)的 `run-89b1c480-f924-4e80-bbef-ae888790730f`。前 4000 刻有 25 组 36 机位，正文 4300 刻共 27 组，放水 504 次、回收 468 次。索引逐组保存实际的机号、操作号、转换序号和发射序号，机号及状态索引均从零开始。每对记录匹配同一槽位、实例、真实输入产物、流体目标与回装结果。首包缺少容器实例观测区间，按当前收集判据为 `MISSING_TARGET_OBSERVATION`。[kit05 的独立复跑](../farm/tower-kit05-pairs.json)再次取得同样的 972 对换桶记录，收集判定见[农场复核](../farm/README.md)。

在仓库根目录执行下列命令，可离线复算货量和期末盘点，核对取货请求、同一次操作的各步与实体结算。

```powershell
python -B evidence/v1.3/native/verify.py
```

按[离线引擎说明](../../../docs/engine.md)准备 Java 25 和 `RSL_ENGINE_HOME`。将 `$kit` 设为解压后的 v1.3 包目录，`$work` 设为待创建的独立目录。复跑从包内 `examples/twin/profiles/lab-fabric.json` 取档案，依次检查新运行的原件、规格标识和预期原判。通过 `--case pulse` 可单独跑一项。

```powershell
python -B evidence/v1.3/native/reproduce.py $kit $work
```

若保留了上述原运行的各工程目录，可用 `verify.py --original <早期工程父目录> --kit05-original <kit05 工程父目录>` 对照原始序号和事件载荷。附加 `--tower <首包塔原件的 observations.json>` 可逐项重建索引。新运行产生独立的运行号。
