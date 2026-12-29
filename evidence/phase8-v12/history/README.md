# 物流、农场与恢复

这里的六个工程用普通 RSL 测试体生成候选。命令使用解压包中的工具、标准库和 Fabric 模组，输入与输出在新的工作目录中隔离。原生试验使用 Minecraft Java 26.4.1。每次运行换一个目录名作为 `--id`，输出在 `.lab/phase8-v12/history/<id>/`。在仓库根目录执行命令，用 `$kit` 指向实际解压目录。

发行包中可直接运行的两个入门工程也已在开发包上核对。按 [物流与统计教程](../../../docs/farm.md) 跑 `examples/validation` 的 `Inventory`，两个试次净增 4 和 7 件，平均 5.5 件，见 [SDK 及命令输出](checks/guide-farm.json)。按 [历史教程](../../../docs/history.md) 跑 `examples/retake` 的 `Arrival`，原输入恢复为 L3，改变输入后动作前一致，首次差异位于第 0 刻动作，见 [恢复及分支记录](checks/guide-history.json)。

## 发行压缩包复验

[正式发行包的核对记录](final/README.md)包含对上一轮 10 份观测的完整离线重判和统计复算，并单列正式包重新执行的原生试验。

## MCP 候选包复验

[terminal-mcp 验收](release-mcp/README.md) 单列本次新开的原生运行与使用新工具重判的旧记录。下文的 release-01 和开发期数据保留原来的运行号与采集环境。

## v1.2-stage8 第一版复核

在解压目录之外设置独立运行目录与状态目录。以下四份结果来自第一版候选包 release-01，输入保留各自标注的来源。

| 结果 | 核对内容 |
|---|---|
| [历史重读](release-01/readback.json) | 旧版五份分支、双维度坐标、指定试次与边界、缺失快照、矿车、跨订阅窗口、配对及自然收集 |
| [等待与结算](release-01/windows.json) | 真实流水改时副本在第 1、3、5、9 刻进入、死亡、结算并送达。另核对缺结算、无死亡、身份不匹配、缺玩家参与和跨窗在途 |
| [手算复核](release-01/audit.json) | 17 组物品历史与 18 组统计。包含应报错、应失败、证据不足和零产样本 |
| [服务与 MCP](release-01/transports.json) | Python SDK 分别连接本机服务和 MCP。库存、分歧、降级、联合归因和平均区间一致 |

[31 份原生记录](release-01/records.zip) 与 [运行号和事件索引](release-01/results.json) 一一对应。`timeT` 有 2 份，`clearT`、`cargoT`、`farmsT` 各有 7 份，`dropsT` 有 8 份。15 份通过、6 份失败、3 份证据不足、7 份仅测量。故意换筛、改变输入和漏收都保留了自己的失败判定。独立客户端的对照只引用较早轮次的原始记录。

用 [迁移复核](release-01/bundle.json) 查看 6 组父子比较、5 个统计计划、快照所在位置和天气记录。以下命令重新绑定归档内的运行目录，重新读取两份父运行 `pre(2)` 的库存、运动状态与计划刻，按归档内的试次和输入确认分歧位置，并从原始事件复算每份统计计划。

```powershell
python -B evidence/phase8-v12/history/bundle.py --release $kit --id relocated01 --archive evidence/phase8-v12/history/release-01/records.zip
```

### 第一版恢复记录

首轮 `timeT` 使用未声明天气的 `Dock`。原运行第 2 刻的快照标明降雨。父子停服后分别读取各自 `world/data/minecraft/weather.dat`，父运行下雨，子运行晴天。引擎在应用快照前发现 `weather` 不符，拒绝安装。重新执行后完整历史与父运行一致，保留为 L2。下表中的 `clearT` 使用另一个显式冻结天气和时间的工程副本。

| 组别与作用 | 运行号前缀 | 结果 | 复核内容 |
|---|---|---|---|
| timeT 原环境 | `1e8ff6b2` | 通过 | 父快照天气为雨，无雷电 |
| timeT 重跑 | `3c735e87` | 通过，L2 | 子世界晴天。快照未应用，完整历史一致 |
| clearT 固定晴天 | `962c7303` | 通过 | 第 2 刻有两个中继器计划刻，移动物品 5 件，两处容器分别有 15 件和 1 件 |
| clearT 原样恢复 | `c75742c3` | 通过，L3 | 快照已安装，整段历史一致 |
| clearT 改第二路输入 | `942df14b` | 失败，L3 | 分支前缀一致，第 2 刻动作首次出现差异。第二路只接收一次新动作，子运行自己的断言失败 |
| clearT 删除计划刻 | `74dbf92a` | 通过，L2 | `blockTicks` 缺失，拒绝安装。按底本重跑后完整历史一致 |
| clearT 交换同刻顺序 | `500bc0c9` | 机器通过，L1 | 快照应用后第 6 刻 `tick` 阶段的第 11 号调度事件不同，保留该次尝试 |
| clearT 分歧后重跑 | `a0b437f2` | 通过，L2 | 单独留号。原输入与整段历史一致 |
| clearT 物流与信号联动 | `e8d4a970` | 通过 | 等待条件同时读取箱中数量和批次送达量，随后实际驱动信号并检查灯与送达结果 |

### 第一版物流与自然组

| 工程 | 实际记录 |
|---|---|
| Manifest、Truncated | 旧 16 加新 8。第 193 刻总入箱 24、净增 8、新货 8。截短到第 66 刻，入箱 8 件中新货为 0 至 8，验收证据不足 |
| Sort、WrongSort | 正确筛选通过，错误筛选失败。各自 38 和 32 条物流事件，均无采集缺口 |
| Split | 第 44 刻四个子体，第 45 刻各自结算 1、2、0、0 件。每个子体有独立身份 |
| Copper、AmbiguousDrive | 第 1 刻消耗 1 件煤，100 和 200 刻各完成一次转化。另一装置第 9 刻确认条件曾成立，第 10 刻读数仍有歧义，未施加依赖它的 `release` 动作 |
| Live、LiveWrong | 每个工程各三轮。六轮都在第 10 刻进入、第 11 刻死亡并实际掉落一件。正常组在第 19 刻收齐，错误目标组到第 91 刻仍未送达，三次均失败 |
| NoLoot、InitialInside | 无掉落组第 81 刻结算为空，列为未覆盖，证据不足。另一组实体初始就在范围内，未发生进入事件，第 4 刻超时失败 |
| NightWatch、Loaded | 851、852 两轮各 260 刻全程参与，分别实际生成 1 只和 0 只，均零收集。仅加载轮无参与和生成 |
| Catchment | 852、853 两轮各 1800 刻全程参与。852 零生成、零收集。853 生成 2 只及其 5 个分裂子体，606 和 995 刻共掉落 4 件，614、622、1003 刻收齐。每游戏小时 0 和 160 件，均值 80 |
| Sortie | 两轮 7200 刻均全程参与，窗口内实际新增 19 件和 3 件。第 6966 刻各入桶 8 件，新货分别为 0 至 8 和 0 至 3。第 7200 刻两组全入，合计旧货各 16 件，总入桶 35 件和 19 件，新货分别有 19 件和 3 件，均值 11 件 |

## 从已有记录复核

```powershell
$kit = 'dist/RSL-0.1.0-v1.2-stage8'
python -B evidence/phase8-v12/history/readback.py --release $kit --id read01
python -B evidence/phase8-v12/history/audit.py --release $kit --id arithmetic01
python -B evidence/phase8-v12/history/windows.py --release $kit --id clocks01
python -B evidence/phase8-v12/history/transports.py --release $kit --id sdk01
python -B evidence/phase8-v12/history/bundle.py --release $kit --id storage01 --archive evidence/phase8-v12/history/checks/warehouse11/records.zip
& "$kit/rsl.bat" history show evidence/phase8-v12/history/records/Crown/history.rsev --at 2gt --phase pre --json
& "$kit/rsl.bat" history compare evidence/phase8-v12/history/records/Crown/history.rsev evidence/phase8-v12/history/records/diverged/history.rsev --json
```

`readback.py` 直接读 `records/` 中开发过程中各次真实原生运行的归档。每个目录有原始压缩流水和原始裁判报告。按当前包重读时不运行 Minecraft。要独立查看，可以复制任一 `.rsev` 并改名。`audit.py` 通过打包的 `logistics_review` 和 `farm_statistics` 提交可手算的流水与统计计划，保存完整请求和响应，检查联合可能性、同刻采样、去重、转换、配对、缺席和分位数。

`bundle.py` 把归档中各次运行的报告、历史和规格复制到新名字的目录，不使用原路径。逐次核对实际运行号、候选号与判据号。有分支时分别对照完整历史和分叉前缀。对统计计划，按每份报告的运行号重新绑定样本，核对每行的测量值、原始数据、配对与分布。

`windows.py` 编译 `Delayed`，把原生 Live 事件的**副本**调整到可手算的 1、3、5、9 刻，让解释器和离线判定依次读取进入、死亡、结算、送达。缺失结算、死亡未发生和错误实体身份单独重放。脚本另用 NightWatch 的原始参与记录、删除首段的副本和明确离开的副本核对自然产量断言。见 [windows10a.json](checks/windows10a.json)。

`transports.py` 从解压包导入 Python SDK，分别通过本机服务和 MCP 执行历史查询、比较、恢复降级、归因和统计。`checks/` 收录开发过程中的分轮复核。[协议对照](checks/bridges10.json) 中两种调用方式的首次分歧、库存、组判定和平均区间一致。[readback10a.json](checks/readback10a.json) 保留原生随机状态、观察窗口、生成量、实际在位时长和耗时。[audit10.json](checks/audit10.json) 包含合堆、分箱、跨窗、三对等权比较、缺项和 72000 刻中只参与 100 刻等手算输入。实际连接试验每轮为 260 刻。

| 工程与记录 | 实际操作 | 可核对的结果 |
|---|---|---|
| assay / Sort、WrongSort | 共用进料口投入 3 件石英和 5 件紫水晶碎片，再改变过滤漏斗的占位物品 | 正常时主箱 5 件紫晶、旁箱 3 件石英、过滤槽保留 41 件紫晶。错筛时主箱 3 件石英、旁箱 5 件紫晶，原断言失败 |
| quay / Mixed、Partial | 旧 16 件海晶碎片与新 8 件合堆 | 全入时入箱 24、净增 8、首次新货 8。只转出 8 件时新货在 0 到 8 件之间，证据不足 |
| quay / Manifest、Truncated | 预装 16 张纸的箱子矿车在轨道上，向其第 0 槽投入 8 张纸 | 第 9 刻首次入桶，第 193 刻全入，共 24 张，净增和新品均为 8。第 66 刻截断另一轮，仅转 8 张，新货区间为 0 至 8 |
| quay / CrossOne | 一旧两新合堆，漏斗在第 1、9、17 刻各送一件 | 第 9 刻确认所有相容历史都曾恰好送达一件新货，继续 10 刻后确认共两件。第一个成立时刻随来源分配而异 |
| quay / Transfer | 同一表达式要求木桶中有 4 件，且批次首次送达数等于本刻实测库存 | 第 45 刻动作后满足，下一刻驱动第 1 路。第 52 刻同时核对灯已亮、该批共送达 4 件 |
| quay / AmbiguousDrive | 第 9 刻已证实曾有一件新货，下一刻要求用当前数量驱动端口 | 第 10 刻数量仍可能为 1 或 2。`release` 列入未执行，服端没有驱动读回 |
| foundry / Copper | 熔炉、漏斗和木桶共用一条流水 | 第 1 刻消耗一块煤，第 100、200 刻各把一件粗铜熔成铜锭，第 109、209 刻分别送达 |
| kiln / Live、LiveWrong | 实体进入篝火区、死亡，按原生结算的黏液球追踪到箱 | 正常记录中第 10 刻进入，第 11 刻死亡掉落一件，第 19 刻到箱。改查另一个箱子的实际有掉落记录失败 |
| kiln / NoLoot、InitialInside | 蠹虫进入并死亡，另一轮在初始位置等待进入事件 | 第 81 刻蠹虫掉落为空，`death_to_box` 未覆盖。初始已在范围内没有发生进入，等待失败 |
| kiln / Split | 较大的史莱姆被篝火杀死后分裂 | 第 24 刻母体死亡且没有掉落，第 44 刻出现两个子体。第 45 刻子体分别掉落 1 件和 2 件，各自的 UUID、批次和父子关系都保留 |
| marsh / NightWatch | 世界种子 0，试验随机种子 851，区块 (14,18)，玩家在 (232.5,52,296.5) | 预热结束后 260 刻均在位且参与，实际生成和收集均为零 |
| marsh / Watch852、Loaded | 固定场地更换试验随机状态为 852，另用 851 做仅加载对照 | 852 轮仍全程参与，第 111、149 刻各生成两只，合计 4 只不同 UUID 的史莱姆，收集为零。仅加载轮没有玩家参与与生成 |
| marsh / Harvest | 在生成平台增加三条灵魂营火、漏斗和木桶 | 720 刻内第 279 刻自然生成一只史莱姆，移动轨迹越过平台边缘，收集量为零 |
| marsh / Enclosed | 给上述平台增加围墙，观察 3600 刻 | 第 393 刻生成一只宽约 2.08 格的史莱姆，轨迹中最低参考点高度为 9，未观察到掉落，保留零收集 |
| marsh / Catch852、Catch853 | 收集沟宽 6 格，营火下设漏斗与木桶。在同一装置固定站位 (232.5,36,296.5)，预定两组随机状态各测 1800 刻 | 两轮均全程参与。852 轮生成 1 只，收集 0 件。853 轮生成 3 只，另有两个分裂子体。第 255、659 刻分别掉落 1、2 件，第 263、667、675 刻入桶，均只计一次。折合每游戏小时 0、120 件，均值 60 |
| winch / ScanEast2、ScanWest2、ScanEast4、ScanWest4 | 同一世界副本在 (172,126,226) 安装朝东和朝西的漏斗，各投 2、4 件铜锭 | 两组试验随机状态分别为 340、341。每轮 48 刻，同组两朝向各为每游戏小时 3000、6000 件。调换两份报告后有一对方向不符，完整比较证据不足 |

## 从源码复跑

```powershell
python -B evidence/phase8-v12/history/native.py --release $kit --id dock01 --sections intake sort
python -B evidence/phase8-v12/history/native.py --release $kit --id cart01 --sections minecart uncertain transfer
python -B evidence/phase8-v12/history/native.py --release $kit --id metal01 --sections cooking
python -B evidence/phase8-v12/history/native.py --release $kit --id fire01 --sections drops split
python -B evidence/phase8-v12/history/native.py --release $kit --id marsh01 --sections natural
python -B evidence/phase8-v12/history/native.py --release $kit --id chute01 --sections harvest catchment
python -B evidence/phase8-v12/history/native.py --release $kit --id warehouse01 --sections warehouse
python -B evidence/phase8-v12/history/weather.py --release $kit --id free01
python -B evidence/phase8-v12/history/native.py --release $kit --id resume01 --sections recovery
python -B evidence/phase8-v12/history/stable.py --release $kit --id clear01
```

`native.py` 将所选项目、随包锁文件及初始档案复制到新目录，通过 `compile` 和 `test` 运行。若引擎实际设置与候选引用的配置不同，保留首份冲突记录，将引擎导出的 `active-profile.json` 用于本次工作副本的重编。自然组也可以用 `--profile` 显式给出此前导出的同条件档案。每次掉落试验都保留。自然组在开始两轮运行前写出采样计划，以相同世界种子分别设置试验随机状态 851 和 852，另做仅加载区块的对照。

### 自然掉落与旧矿车合堆

[Sortie](marsh/src/marsh.rsl) 用营火和 84 个漏斗把自然生成的史莱姆及其子体掉落的黏液球汇入一辆预装 16 件同类旧货的箱子矿车。准备期给下方漏斗通电，计时第 6900 刻撤去电源，第 6966 和 7200 刻在动作前读取累计送达。统计用同一报告中的两组订阅读数，分别查看第 0 组和第 2 组。每组两份样本。

| kit11 试验随机状态 | 读取刻 | 自然掉落并进矿车 | 总入桶 | 窗内新货首次到桶 | 仍在途的新货 |
|---|---:|---:|---:|---:|---:|
| 852 | 6966 | 40 | 8 | 0 至 8 | 32 至 40 |
| 852 | 7200 | 40 | 37 | 21 至 37 | 3 至 19 |
| 853 | 6966 | 4 | 8 | 0 至 4 | 0 至 4 |
| 853 | 7200 | 14 | 30 | 14 | 0 |

第 853 组第一次读取时，后续 10 件还没进入这段记录，不能提前计入。到结束时，16 件旧货与新掉落的 14 件全部到桶，净增 14。第 852 组仍有混堆在途，37 件入桶最多含 16 件旧货，因此最少 21 件新货。两组最终新货均值为 17.5 至 25.5 件。

更早的两个 1800 刻试次在第 1500 刻放行，分别自然生成 1 只与 0 只，均无掉落。另一次把设备整体抬高、将矿车放到末端漏斗下方的短试次也无掉落。三个短试次分别留档，不并入 7200 刻的分布。查看 [五份运行及装置源码](checks/warehouse11/records.zip)、[事件分类和运行号](checks/warehouse11/results.json)、[迁移后的四张统计表](checks/warehouse11/bundle.json)。随机状态固定的是世界随机源的初值，实际出生、分裂、掉落和移动仍逐次按原生记录核对。

### 玩家、收集与统计

用本机已准备好的 26.4.1 客户端和资源执行下面的 `connected.py`。可用 `--runtime` 指向预览启动器生成的 `runtime.json`，用 `--client` 指向本机客户端 JAR。脚本用新的游戏目录和本地集成服，自动进入三个独立世界，前两轮的候选相同，第三轮只加载同一装置。原生连接的玩家由脚本控制。见 [真实连接](records/ClientConnected/client.json)、[虚拟玩家](records/ClientVirtual/client.json)、[仅加载](records/ClientLoaded/client.json) 和 [kit9 复跑](checks/arms9.json)。三组实际参与为 260、260、0 刻，各自产量为零。

```powershell
python -B evidence/phase8-v12/history/connected.py --release $kit --id arms01
python -B evidence/phase8-v12/history/scan.py --release $kit --id scan01 --world $closedTestWorld
python -B evidence/phase8-v12/history/migration.py --release $kit --id moved01 --scan scan01
```

`scan.py` 的 `$closedTestWorld` 是已关闭的测试世界目录，脚本先把它复制到新工程的 `winch/quarry`，再写出采样计划并启动四轮受控投料。实际朝向从原生安装格回读。见 [采样明细](checks/campaigns.json)。

两轮自然收集的原生记录见 [Catch852](records/Catch852/report.json)、[Catch853](records/Catch853/report.json) 和 [样本计划与统计](checks/catchment.json)。重跑时保留每轮观测，按本轮生成的 UUID、子体归属和实际掉落核对。生成数量、位置和死亡时间会随原生过程变化。

`windows.py` 另在 Catch853 的内存副本上将收集订阅移到第 260 刻，保留全部原始物品流水。第一件在第 255 刻掉落，到第 263 刻才送达。延后起点后，剩余 1540 刻的总入箱量仍为 3 件，其中窗内新产并首次入箱的数量为 2 件。

`migration.py` 用于本次试验的专用底本，其中坐标 (−39,91,36) 有单槽海晶碎片木桶。脚本在 `scan.py` 的隔离工程内切换两个同名副本，把槽位从 7 件改到 9 件，保留世界种子，最后恢复副本的原位置。迁移后的 `post(10)` 与原记录相同。恢复返回 `WORLD_BASELINE_CHANGED` 并指出具体区域文件和所需场地修订。可按 [migration.json](checks/migration.json) 中的偏移解压对照 [原区块](checks/before.nbt.zlib) 和 [另一个副本的区块](checks/after.nbt.zlib)。

Python SDK 的 `client.logistics_review(**request)` 接收按顺序排列的物品事件、目标集合、采样和断言。参考 [audit.py](audit.py) 的 `shipment`、`cart`。对实际运行用 `client.farm_statistics(plan,samples)`。预先填写 `plan.frozen` 中各样本的 `id` 和固定条件，再把对应 `id` 与报告路径 `report` 写进 `samples`。成对统计使用 `pairs`、`compareBy` 和 `threshold`，示例见 [scan.py](scan.py) 中的 `roster`。自然条件可按指定 `observer` 分别要求全程在位 `requireAfk` 和全程参与 `requireParticipation`，用 `responsibility` 指明 `site`、`script` 或 `machine`。

读速率时，报告的 `window` 与统计样本的 `observationWindow` 均保留订阅时刻、游标以及截止时刻动作前的事件序号。第 4 刻投料后订阅，到第 7 刻读取，分母为 3 刻。附录 [readback.py](readback.py) 的 `rate_windows` 复用 `native/records.zip` 中的两次实际运行，既核对冷却期间零收集，也核对第 5 刻送达一件时每游戏小时 24000 件。第 7 刻新投入的绿宝石不计入本窗。

## 恢复覆盖与分支

`weather.py` 先按工程原始环境做一次原输入恢复，记录实际等级。如果两次独立运行在动作前遇到不同天气，快照校验会指出 `weather`，重跑按证据标为 L2 或 L1。最初使用的 `native.py --sections recovery` 要求 L3，未达到时会停止。`stable.py` 在新副本中声明晴天，关闭天气和时间推进并设时间为 6000，再做同一组恢复、分支和混合读值试验。两种环境分开记录。

父记录 `Crown` 在 `pre(2)` 保存 `history/0/pre-2.rssp`。此时一个掉落物仍在下落，携带 5 件紫水晶碎片，另一路漏斗和木桶分别有 15 件和 1 件海晶碎片。两条中继器计划刻均剩 4 刻，优先级相同。

| 状态 | 记录及校验 |
|---|---|
| 世界 | 版本、种子、分区、范围、区块加载与强制加载、时间和天气。计划刻按剩余时间、优先级与原顺序重建 |
| 方块和容器 | 范围内方块状态、方块实体 NBT、四个容器及其槽位数据、流体计划刻与方块事件，安装后回读 |
| 实体 | 范围内实体的 UUID、类型、NBT、上一位置、年龄与随机状态。已验证对象为移动掉落物 |
| 脚本和观察 | 从冻结输入重建到动作前，核对脚本位置、等待、分支、驱动、读值、事件和探针游标，然后安装并回读原生快照，从本刻动作继续 |
| 降级 | 控制器玩家、需要额外 AI 状态的实体、遗漏字段或无法重现的状态记录原因。无法核准快照时比对基线重跑，无法复现或缺底本时保留 L1 历史 |

| 子记录 | 对照结果 |
|---|---|
| restore | 原输入。完整事件、波形、移动和库存一致，L3 |
| branch | 在同一 `pre(2)` 把第二路输入改为高。前缀一致，首次差异是第 2 刻动作，子运行自己的断言失败 |
| missing | 在快照副本中删除 `blockTicks`。诊断指出缺项，L2 基线重跑一致 |
| diverged、swap | 在副本中颠倒同刻顺序。第 6 刻出现首个事件顺序差异，保留 diverged 记录，另一次 swap 基线重跑一致，L2 |

[kit10 重跑记录](checks/recovery10.json) 列出了这一组新的父子运行号、完整重放结果和保留的分歧尝试。顺序交换时，机器自身的断言依然通过，但轨迹从第 6 刻起不同，恢复等级保留为 L1。另起的基线重跑才得到 L2。

在 [另一个工程](checks/different-profile.json) 的快照副本上替换 `profileId`，恢复端因档案冲突拒绝安装。基线重跑与旧报告的初始事件时间也不同，记录第一次差异并保留 L1。对于 [双成员组](checks/role-restore.json)，选取 `member=1`、`role=dock` 的运行恢复，按原输入重跑得到 L2。新运行有独立回执，可查回同一验收修订，分支字段保留原组号。用 `restore_member.py --release $kit --id member01 --member $runFolder --at 3` 可在副本复验。对带快照的原运行，传对应保存时刻并加 `--wrong-profile` 可复验另一档案。

归档移动到新目录时，`saved` 仍表示采集时是否写入成功，`available` 根据当前文件给出。见 [导出前后对照](checks/snapshot-files.json)。[旧版本五份报告](checks/earlier-branches.json) 仍保留原分支关系和历史结论，按当前工具查看时标明 `HISTORICAL`。

`report.json` 中的原始运行号、判据号、父子关系、对照范围和首次差异与归档对应。`history show` 显示已记录的前后采样边界、实际库存和实体最近一次出现的位置。独立归档没有冻结底本时，请求恢复会列出缺失的蓝图、规格和档案。

