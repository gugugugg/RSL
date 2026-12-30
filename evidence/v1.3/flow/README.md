# 联合物流复核

[验收判例](../../../RSL-v1.3-接口与验收.md#matrix)中的 L1 至 L4 和 F2 使用三组输入。手算反例检查判定规则，原生试验检查动作和盘点是否相符，旧档复判检查修订兼容性。[复算实录](results.json)使用 v1.3 第五次打包的工具副本（kit05），由包内类库复算 28 个构造输入、四份已有原生流水和 200 组旧判据。JDK 25.0.2 顺序执行，堆上限为 256 MiB。

## 先看一个可直接运行的反例

在仓库根目录打开 PowerShell 7。令 `$kit` 指向解压的 v1.3 工具目录，`$jdk` 指向 JDK 25 安装目录。

~~~powershell
& "$kit/rsl.bat" api logistics_review '@evidence/v1.3/flow/split.json' --json
~~~

[输入](split.json)把一张旧纸和一张新纸混在同一槽，分别送给东西两箱。两种分配都符合观测。三个检查依次为 PASS、FAIL、INCONCLUSIVE。并集首达 1 张，同时各有新纸为假，东箱单独是否收到新纸无法确定。整体 FAIL 来自第二项，命令的退出码为 1。

## 复算方法

[脚本](replay.py)用 JDK 25 编译一个[只读调用入口](FlowProbe.java)，再把每组输入分别交给 FlowLedger.review、LogisticsWait.review 或 LogisticsWait.collection。脚本只把临时类文件写进工作目录。JDK 25 已在 PATH 中时可以省略 --jdk。

在结果文件中可按下列关系核查转换和运输。

- `lineage` 让一个水桶倒空、经过搬运、重新装水后到箱。实读选中 1 件、首达 1 件、损失 0 件。途中空桶在 `convertedInTransit` 中列为在途子项。另把自然掉落的生肉加工成成品，普通批次查询认出成品来源，首达 1 件。按成品统计的实际掉落数为 0，收集率无定义。加工前已到炉内的原料，在逐批期限和生产窗口末的库存分别为 1 和 0。
- `inbound` 从上箱抽入 1 件后锁斗 3 刻，外推 0 件，余 1 件。解锁后矿车收到 1 件，固定接收者收到 0 件。`transport.paths` 按 `kind` 分列外推、抽入和拾取。`transfers` 列出能与流水核对的槽位、容器实例和数量，`unlinkedAccepted` 列出仅见操作回执的接受量。由 `queueIndex` 到 `transport.queues` 查同一台漏斗的峰值和末量。接收者变化时，队列仍只算一份。

~~~powershell
python -B evidence/v1.3/flow/replay.py --kit $kit --jdk $jdk --native evidence/v1.3/native/facility/history.json --routing evidence/v1.3/native --unload evidence/v1.3/native/transfer/history.json
~~~

使用工程构建的核心类时，可把 --kit 指向带 Gson 的解压工具目录，再加 --classes rsl-core/build/classes/java/main。若手头有旧版原生档案，可在同一条命令中加入新旧核心对照。

~~~powershell
python -B evidence/v1.3/flow/replay.py --kit $kit --jdk $jdk --native evidence/v1.3/native/facility/history.json --routing evidence/v1.3/native --unload evidence/v1.3/native/transfer/history.json --legacy dist/RSL-0.1.0-v1.2-stage8 --archive .lab/phase8-v12 --archive .lab/workshop/slime/project/out/runs --inspect run-9b7ad2d5-b738-4ff0-9425-bbb45be7b697
~~~

每个 --archive 可换成包含 report.json 与 observations.json 的旧运行目录。脚本按 runId 去重，用封存的 clauses 选择试次原始 history，比较两版判定器序列化出的完整物流结果。可选的 --inspect 用指定旧运行的内存副本对照新语义。开发机这两个目录共取到 115 个独立运行和 200 组判据，165 组通过、17 组失败、18 组证据不足，结果逐字节一致。

## 核对结果

| 判例 | 输入与实测 |
| --- | --- |
| L1 | [原生夹具](../native/facility/summary.json)的运行 run-a9f56aec-4016-480a-a3db-28301c184bdf 有 53 条物流事件、722 条操作、0 条物流缺口。换桶包括两次取水和一次放水。炉料与副产物同属一次操作，分两步记账。复算期末库存 688 件，与原生末样一致。 |
| L2 | 在分仓输入上去掉旧纸，让同一张新纸先后经过两箱，再回流和离箱。两箱单独与并集首达均为 1，未达在途为 0。改为途中交给外部夹具，首达前损失含外流 1 件，未达在途为 0。给同一物理槽的两件物品不同改名组件，或将单件库存的转出量改为两件，均得到 ERROR。 |
| L3 | 工坊旧档 run-9b7ad2d5-b738-4ff0-9425-bbb45be7b697 在 2217、2218 刻有 3、5 件来源缺口。按原修订复算仍为 INCONCLUSIVE。只在内存副本上选新修订作对照，出生率为每游戏小时 300 只，出生断言通过，归属仍为 INCONCLUSIVE。另构窗前混入、独立封闭批次、分裂后空结算，分别核对未决归属、独立送达、1 次出生和 0 件掉落。投料请求为 3 件、仅能回读 1 件时，无法证明恰好送达 2 件或至多送达 1 件。 |
| L4 | 夹具六次真实取货和后续六件补货各算一次。部分吸取 1 件、尚余 2 件。一个满载接收者实际拒绝 228 次，补货线上冷却 49 刻。去掉所有 take 操作后保留槽位流水，已确认取货数为 0。单改一条来源槽后值，补货查询 ERROR，另外两项独立查询仍 PASS。构造库存不变的路径，只有尝试记录而未见拒绝条件时归为 UNKNOWN，未更新 3 刻与卸载 4 刻分列。[卸载与恢复](../native/transfer/history.json)在 post(5) 可见 9 件，post(6) 和 pre(11) 无法盘点，到 post(11) 又可见 9 件。 |
| F2 | 3799 刻掉落，固定截止为 pre(4000)，逐批期限为 post(4099)。把送达改为 4050、4099、4100，限时送达分别为 1、1、0 件，固定窗口首次到达均为 0。去掉截止末样为 INCOMPLETE。给另一件实际掉落两个可能来源，两条同批历史分别为收 1 掉 1、收 2 掉 2，收集率上下界均为 1。另测两件期限不同，合堆后同时到箱，其中一件逾期，收集率为 0.5。零掉落与可能零掉落均无比例值。 |

### 换桶后的去向

脚本中 `--routing` 读取同一装置的两次原生试验。两次期末盘点都是 11 件。按第一次试验的持续锁定和第二次试验的短脉冲分别核查，空桶去向不同。

| 流水与原判 | 全装置外推件数 | 抽入件数 | 拾取件数 | 目标箱空桶首达 | 空桶在途 |
| --- | ---: | ---: | ---: | ---: | ---: |
| [持续锁定](../native/routes/history.json) · FAIL | 8 | 4 | 3 | 0 | 1 |
| [三刻脉冲](../native/pulse/history.json) · PASS | 9 | 5 | 3 | 1 | 0 |

脉冲试验第 4 刻序号 47 放水，序号 49 从同一物理槽抽入空桶，第 12 刻序号 71 推入末桶。表中前三列按动作分别计件，同一只桶贡献一次抽入和一次外推。每条边按来源槽、去向槽及两侧实例与物品流水核对。按装入的水桶批次追踪，或限定产物为空桶，首达均只算 1 件。

原生场景的机位、事件和重跑版本见[原生采集记录](../native/)。表中带运行号的数字对应指定运行。其他构造与改量均为离线输入，未改写原件。
