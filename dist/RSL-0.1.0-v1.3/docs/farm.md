# 物流与农场

## 从随包工程读取两轮库存

在解压目录中用 PowerShell 7 执行。这里使用 `examples/validation` 的 `Inventory` 测试，两个试次分别向同一个木桶注入 4 件和 7 件绿宝石。运行前准备好离线原生引擎和 Python 3。把报告路径传给 Python SDK，即可直接按试次取数。

```powershell
$project = Join-Path $PWD 'examples/validation'
$built = .\rsl.bat compile --test Inventory --project $project --json | ConvertFrom-Json
$base = .\rsl.bat test Inventory --project $project --blueprint $built.blueprint --offline --json | ConvertFrom-Json
$env:RSL_FARM_REPORT = $base.report
@'
import os
import sys
sys.path.insert(0, 'sdk/python')
from rsl import Client

plan = {
    "metric": "net", "item": "minecraft:emerald",
    "frozen": [{"id": "small"}, {"id": "large"}]
}
samples = [
    {"id": "small", "report": os.environ["RSL_FARM_REPORT"], "trial": "case-1"},
    {"id": "large", "report": os.environ["RSL_FARM_REPORT"], "trial": "case-2"}
]
with Client() as rsl:
    stats = rsl.farm_statistics(plan, samples)
    for sample in stats["samples"]:
        row = sample["raw"]
        print(sample["id"], row["initial"], row["ending"], row["net"])
    print(stats["valid"], stats["distribution"]["mean"])
'@ | python -B -
```

先在 `plan.frozen` 中确定要收集的试次、场地和条件，再将同名样本绑定到报告。前两行输出依次给出期初库存、期末库存和净增，分别是 `small 0 4 4` 和 `large 0 7 7`。两轮有效，平均净增的上下界均为 5.5 件。预热产生的存量计入期初。多试次报告用 `trial` 指定试次。重复提交同一运行、同一试次的报告不会增加有效轮数。

## 合堆后能确认多少新货

下面这段独立的 Python 示例从解压目录运行，不启动游戏。它复算一份已知流水。矿车原有 16 张纸，又投入 8 张纸，第一次只转出 8 张。分别把最后一笔的数量设为 8 和 24，观察各自可以证明的范围。

```python
import sys
sys.path.insert(0, "sdk/python")
from rsl import Client

cart = "entity:cart#0"
paper = "minecraft:paper"
stock = [
    {"kind": "initial", "item": paper, "count": 16, "to": cart},
    {"kind": "inject", "item": paper, "count": 8, "to": cart, "batch": "parcel"},
]
queries = [{"id": "arrival", "targets": ["barrel"], "batch": "parcel", "item": paper}]
checks = [{"query": "arrival", "op": "==", "value": 8}]
with Client() as rsl:
    for count in [8, 24]:
        sent = {"kind": "move", "item": paper, "count": count, "from": cart, "to": "barrel#0"}
        report = rsl.logistics_review(stock + [sent], queries, checks=checks)
        q = report["queries"][0]
        print(report["status"], q["intake"], report["net"], q["firstDelivery"])
```

| 转入木桶 | 入箱量 `intake` | 整体净增 `net` | 新货首次到箱 `firstDelivery` | 能否断言 8 件全到 |
| --- | ---: | ---: | --- | --- |
| 8 | 8 | 8 | 0 至 8 | `INCONCLUSIVE` |
| 24 | 24 | 8 | 8 | `PASS` |

`targets` 可以指定一个槽位、整个容器或多个目标的并集。同一件物品离开后再次回到同一目标集合，首次到箱量仍只算一次。来源无法区分时，判定器保留所有符合数量守恒和先后顺序的分配。一条 `{"all":[...]}` 在每种可能的分配中先合取再判定。相互矛盾的完整流水会返回 `ERROR`。

## 在自己的工程中观察收集路径

以下是测试体的时间线片段。机器需公开投料点 `feed`、实体入口 `inlet`、处死区域 `hearth` 和目标箱 `storage`。先用已知批次验证运输，再追踪指定史莱姆真实死亡结算的掉落。

```rsl
inject stack(mc.slime_ball, 8) into dut.feed as parcel
expect eventually deliveredOnce(parcel, dut.storage) == 8 within 1200gt
inject entity(mc.slime, size = 1) into dut.inlet as traveler
expect eventually entered(traveler, dut.hearth) within 1200gt
expect eventually killedIn(traveler, dut.hearth) within 400gt
let drops = deathDrops(traveler, mc.slime_ball)
if drops.count > 0 {
    expect eventually deliveredOnce(drops, dut.storage) == drops.count within 1200gt
} else {
    uncovered("death_to_box")
}
```

最后一个窗口从死亡结算开始。结算缺失时保留证据不足，后续依赖读取列入未执行。确认无掉落时，`uncovered` 标明收集路径尚未覆盖。有掉落但未在期限内送达会产生失败记录。分裂的子体保留各自的身份和掉落批次，原实体与子体可沿 `parent` 查回。

自然组另用一个测试体，环境要启用自然生成并设好挂机站位。下面的 `floor` 和 `stock` 分别是公开的生成区域、收集箱区域。

```rsl
observe naturalSpawns(mc.slime, region = dut.floor) as group
observe newDeliveries(dut.stock, mc.slime_ball, source = group) as collected
wait 1800gt
report rate(group)
report rate(collected)
```

`rate` 从实际订阅位置之后计到截止刻动作前，折合每 72000 游戏刻的数量。零时长返回 `ZERO_OBSERVATION_WINDOW`。若第 255 刻掉落、第 260 刻才开始收集订阅、第 263 刻入箱，入箱量增加一件，窗内新产到箱量不增加。可通过 [历史回看](history.md) 核对原始事件。

## 冻结统计条件

| 目的 | `farm_statistics` 的计划参数和读回字段 |
| --- | --- |
| 选择指标 | 用 `metric` 指定测量项，用 `item`、`entity`、`group`、`query` 锁定观测对象。选择 `report rate(group)` 对应的组，也能读同一出生群体的 `settlements` 和 `settledDrops`。 |
| 核对条件 | `windowGt` 是完整观察刻数，`observer` 指定玩家。`afkGt`、`eligibleGt`、`participatedGt` 分别记录在位、具备资格和实际参与生成判定的时间。确认离开时保留完整分母和零产。 |
| 对全程承诺归责 | `requireAfk` 要求全程在位，`requireParticipation` 要求全程实际参与。`responsibility` 为 `site`、`script` 或 `machine`。场地条件失败、脚本错误和机器违约分别列出。缺必要参与证据时条件为 `UNKNOWN`。 |
| 比较两组 | `pairs` 的每项含 `id`、`left`、`right`，引用预定样本号。`compareBy` 声明比较变量。每对取左减右，全部有效对等权计算。用 `minimum` 指定最低有效数，默认要求全部预定配对。 |
| 判断阈值 | `threshold` 形如 `{"op":">","value":0}`。`statistic` 默认为 `mean`，也可用 `median`、`p90`、`percentile`。最近秩法下 0 和 20 的中位数为 0。归因范围跨越阈值时保留 `INCONCLUSIVE`。 |

没有阈值时结果以测量为主，查看 `valid`、`scheduled`、`samples`、`pairs`、`excluded` 和 `distribution`。更换世界种子时分列统计。接口同样可以用 `rsl.bat api logistics_review @request.json --json`、`rsl.bat api farm_statistics @request.json --json` 或 MCP 调用。

### 正式指标与来源

`metric` 直接选测量项，`sourceMetric` 只用于 `count`、`rate` 和 `perGameHour`，默认 `firstDelivery`。`count` 可选实体数和物品件数。后两项按每 72000 游戏刻折算，只接受在窗口中累计的量。样本序号 `ordinal`、窗口长度和挂机时长只用于核对条件，不能作为产量。

| 计量 | 可用的 `metric` | 允许折算每游戏小时 |
| --- | --- | --- |
| 窗内自然出生、进入、分裂、子代和结算的实体数 | `naturalSpawns`、`entered`、`splits`、`children`、`settlements` | 是 |
| 截止时尚未见结算的实体数 | `unsettled` | 否 |
| 产物、净增、运送和损失件数 | `settledDrops`、`generated`、`net`、`intake`、`firstDelivery`、`lossBeforeDelivery`、`dropped`、`onTime` | 是 |
| 开始与截止时的存量、在途和去向 | `initial`、`ending`、`targetEnding`、`inTransit`、`inTarget`、`unknownDestination` | 否 |
| 每条相容历史内按期送达件数占实际掉落件数的比率 | `collectionRate` | 否 |

`entity`、`region`、`by` 约束自然出生来源。若按史莱姆分组核对首次送达，订阅时给 `newDeliveries` 指定 `source = group`，或按真实出生订阅和冻结的 `targets` 另算。仅有无来源到箱流时，即使确实注入并收到史莱姆球，也缺少自然来源证明。`initial`、`ending`、`net`、`generated`、`intake` 和 `targetEnding` 可用 `item` 过滤，不提供按自然出生来源归属的量。

`entered` 必须冻结 `entryRegion`。进入按实际从区域外到区域内的变动判定，窗口内同一身份多次进入只算一次。下面的入口位于 `main` 分区的本地坐标中。`entryBy` 可选 `point`、`overlap`、`contained`，省略时沿用 `by`，再缺省为 `point`。

```python
plan = {
    "formal": True, "metric": "entered", "windowGt": 4000,
    "entryRegion": {"part": "main", "positions": [
        {"x": x, "y": 4, "z": z} for x in range(2, 14) for z in range(1, 4)
    ]},
    "entryBy": "point",
    "targets": ["main@7,1,0#26", "main@8,1,0#26"],
    "frozen": [{"id": "tower"}],
}
```

原生记录的 `entryObservers` 给出入口、空间判据和监听时段。监听覆盖窗口且无人进入，`entered` 为 0。没有匹配的入口证据时保留未观测。目标持有者按分区、位置及可选的槽号核对。木桶槽号从 0 开始，`#26` 可以确认为空，`#27` 超出实际槽数，不能据此判定末存为 0。

只查某处末存时，设 `metric="targetEnding"` 并给出 `targets`。无需额外写到箱查询。系统核对指定持有者的实际盘点、槽位变动前后数量和截止时点。同一试次中无关的自然生成订阅不影响独立盘点。显式要求挂机者在位或收集路径覆盖时，仍核对相应承诺。

### 在运行前登记一对站位

正式统计使用 `rsl-1.0-draft.3`。在两个已经锁定的工程中使用相同的实体、场地、安装位置和测试，唯一改动为 `keeper` 的 X 坐标。下例的 `Trace` 在预热后订阅 `naturalSpawns(mc.slime, region = dut.levels)`，等待 720 刻后用 `report rate(group)` 固定窗口。两侧 `trialSeed` 均为 851，世界种子均为 0。把 `projects` 换成自己的两个工程目录。若两个环境在同一个工程中，分别传入对应的测试名即可。

```python
import sys
import time
sys.path.insert(0, "sdk/python")
from rsl import Client

projects = {"left": "farm-a", "right": "farm-b"}
plan = {
    "formal": True, "metric": "naturalSpawns", "entity": "minecraft:slime",
    "observer": "keeper", "requireAfk": True, "windowGt": 720,
    "frozen": [
        {"id": "left", "afk": {"x": 232.0, "y": 11.0, "z": 264.5}},
        {"id": "right", "afk": {"x": 231.0, "y": 11.0, "z": 264.5}},
    ],
    "compareBy": ["afk"],
    "pairs": [{"id": "station", "left": "left", "right": "right"}],
    "threshold": {"op": ">", "value": 0},
}
samples = []
with Client(mcp=True) as rsl:
    for slot, project in projects.items():
        info = rsl.project_inspect(project)
        build = rsl.design_compile(
            project=project, test="Trace", revision=info["revision"],
            profile_id=info["profileId"], farm_plan=plan, farm_slots={"default": slot},
        )
        job = rsl.sim_run(build["blueprint"], project=project, spec_id=build["specId"],
                          root_job_id=build["rootJobId"], offline=True)
        while not rsl.job_status(job["jobId"], project=project)["done"]:
            time.sleep(0.5)
        result = rsl.job_result(job["jobId"], project=project)
        report = result.get("result", result)["report"]
        samples.append({"id": slot, "trial": "default", "report": report})
    comparison = rsl.farm_statistics(plan, samples)
    print(comparison["status"], comparison["nativeSamples"], comparison["pairs"])
```

编译接口的 JSON 参数名为 `farmPlan` 和 `farmSlots`。同一份计划随冻结规格存档。`farmSlots` 把实际试次名映射到预定样本号，多个试次可以在一次编译中登记。运行时使用编译返回的 `specId`。统计时传成员报告，保留同目录中的原始观测、执行回执、蓝图、规格和历史。统计服务重新判读原件，以原始运行和试次去重。重放、分支和同一试次的工程副本不能增加样本。直接提供数字可作计算演示，此时 `formal` 为假，`nativeSamples` 为 0。早期 `draft.2` 报告沿用原有统计口径。

配对时按实际布置核对跨编译的机器，原始 `candidateId` 仍保留在每个样本中。站位、玩家身份、区块和地形、规则、目标档案、随机序列、输入、预热、观察窗和收集边界均参与核对。只有 `compareBy` 列出且在双方 `frozen` 中预先给出对应值的条件可以变化。两边都缺试验随机序列会得到 `MISSING_PAIR_KEY_randomSeries`。在上述例子中，若左侧出生 1 只、右侧 2 只，则有两个有效试次、一对差值 −1，阈值判定为 `FAIL`。少一侧时仍列出已测一侧，配对原因为 `MISSING_SAMPLE`，结论为 `INCONCLUSIVE`。

### 查明低产或漏收发生在哪个阶段

先看 `samples[].raw.condition.byPlayer` 及 `participationPeriods`。逐个时段核对主体、维度、目标区块和原生判定时间。`requireEligible` 要求全程具备资格。`NOT_SELECTED` 表示有资格但本次未被选中，`INELIGIBLE` 表示无资格，`PARTICIPATED` 表示原版局部生物上限查询实际用到了该玩家。未指定玩家时，同一人须贯穿整个要求时段。甲在位、乙参与不能合并。跨区块出生时，`condition.crossChunkBirths` 还列出发起区块和落点区块。发起时刻的主体证据缺失或仅有区块加载记录时，自然生成的必要条件为 `UNKNOWN`。

再看 `raw.stages` 中各项的单位、来源和上下界。分裂子代跟随原始出生批次。未见结算的生物列为 `unsettled`，仅凭此项无法判断逃逸。首次到箱、在途、已确认损失、未知去向和包含旧货的末存分别列出。未观测到的阶段不会计为零。用 `fromGt` 和 `windowGt` 指定窗口时，已冻结的 `rate` 读数须与起点、时长同时相符。普通到箱查询会根据实际目标物品和批次重算截止刻的数量。

按批次核查收集时，选择 `metric="collectionRate"`，用已有送达查询或 `targets=["main@7,1,0", "main@8,1,0"]` 指定持有者。收集率是每条相容历史内按时首达件数除以实际掉落件数，数值范围为 0 到 1。设置 `windowGt=4000`、`deadlineGt=300` 后，在 `timeline` 内预留 300 刻继续观察。第 3799 刻掉落、第 4050 刻到箱的货符合期限，恰在 `post(4099)` 到箱也符合，两者均不计入截至 `pre(4000)` 的首次送达量。查看 `raw.firstDelivery` 与 `raw.inTransit` 核对产量窗，查看 `raw.collection.onTime` 和 `latestDeadlineGt` 核对期限。清理阶段不能补足观察。

完整观测到的零产量会计入 `distribution.zeroSamples`。零掉落时收集率无定义，`coverage` 为 `NO_DROPS`。若计划还要求验证收集路径，设置 `requireCollection=True`，未触发时相应结论为 `INCONCLUSIVE`。

## 早期专项史莱姆农场

[SlimeFarm](../examples/farm/src/farm.rsl) 的每份候选包含四部分。中央 8×8 石台供史莱姆生成，周围有玻璃壁，石台下方的魂火营火负责处死。漏斗先向东、再向南送入局部坐标 `(14,0,14)` 的木桶。东侧另设相互独立的过滤和混堆实验位。候选共 999 格，其中 197 个漏斗、196 个营火、540 块玻璃、64 块石头和 2 个木桶。

## 运行

先编译 `examples/farm` 的 `demo.farm.SlimeFarm`。把生成的 `candidate.rsbp` 和 `profile.json` 放在同一输入目录。下列命令从仓库根目录运行，示例目录沿用首轮工程的约定。

```powershell
$inputDir = (Resolve-Path -LiteralPath '.lab/main01/farm').Path
$results = (New-Item -ItemType Directory -Path '.lab/farm-example/results' -Force).FullName
pwsh -File scripts/Run-World.ps1 -Offline -Results $results -Id collect -Mode farm -InputPath $inputDir
pwsh -File scripts/Run-World.ps1 -Offline -Results $results -Id leak -Mode farm-leak -InputPath $inputDir
pwsh -File scripts/Run-World.ps1 -Offline -Results $results -Id zero -Mode farm-zero -InputPath $inputDir
pwsh -File scripts/Run-World.ps1 -Offline -Results $results -Id empty -Mode farm-empty -InputPath $inputDir -Window 3600
$client = (New-Item -ItemType Directory -Path '.lab/farm-example/inputs/client' -Force).FullName
Copy-Item -LiteralPath "$inputDir/profile.json","$inputDir/candidate.rsbp" -Destination $client
@{clientWorldSeeds=@(1); trialSeed=1; afkX=8; window=240} | ConvertTo-Json | Set-Content -LiteralPath "$client/farm.json" -Encoding UTF8
pwsh -File scripts/Run-World.ps1 -Offline -Results $results -Id client -Mode farm-client -InputPath $client -Client
```

每次运行使用独立的游戏目录。服务端在世界种子对应的 `15..=25` 区块范围按 X 再 Z 找到首个史莱姆区块，在其西北角 Y=6 安装候选，逐格比对安装结果。观测区强加载，玻璃挂机点由夹具提供。运行器等待实体可更新，再预热 120 刻。自然生成在预热结束后开启。所有原始事件与逐刻读数写入各自的 `farm.json`。

## 受控投料和实体实验

| 模式 | 实际操作 | 检验结果 |
|---|---|---|
| `farm` | 东侧营火上方投下 8 个黏液球。在独立过滤漏斗中以 1 个黏液球和 4 组泥土占槽，同时投黏液球和圆石 | 定量批次在生物实验前到箱。过滤槽增加 8 个黏液球，3 个圆石仍在外面 |
| `farm-leak` | 用红石块锁定局部 X=1 至 6 的漏斗，保留东侧投料路线 | 定量投料仍能到箱，西侧实际掉落漏收须判失败 |
| `farm-zero` | 关闭生物掉落规则，其他条件同参考组 | 进入、死亡与结算有记录，无掉落使收集路径判为证据不足 |

在 400 至 750 刻，每 50 刻从生成台西缘注入一只史莱姆。首只尺寸 2，另外 7 只尺寸 1。初始 X 速度为 -0.56 格／刻。注入后由原版运动、受伤、死亡、分裂和物品转运机制推进。进入处死区的时限为 1,200 刻，进入后 400 刻内须死亡，结算后的送达时限为 1,200 刻。首次到箱依据终端木桶的累计净收取量。末尾仍在地面或漏斗中的物品计为在途，超时按失败处理。无法解释的库存差额单列，不能冒充已确认损失。

`events` 按 `seq` 记录实际观察顺序。使用 `uuid` 跟踪同一实体，分裂时以 `parent` 连接子代，掉落记录以 `mob` 回指死亡实体。死亡结算开始和结束之间成功加入世界的物品才计作掉落。观察器不在物品上写来源标签。库存事件逐刻记录容器净变动，`samples` 保留每刻的地面、漏斗和终端库存供对照。

混堆实验在单独漏斗中预放旧 16 个，再用原版物品合并操作加入 8 个。漏斗逐个向木桶实际转移。设目标批次为 B，累计到箱 A，已产生的其余物品为 O。目标批次到箱下界为观测至当前所有时刻的 `max(0,A-O)` 的最大值，上界为批量和该批出现后到箱总量的较小者。只转出 8 个时为 0 至 8，全部 24 个转出后新产到箱确定为 8。各批边界不能分别相加当成联合精确值。

## 自然生成与配对

`farm-client` 在同一种子分别创建生存客户端角色、旁观客户端加虚拟生存玩家、仅旁观与强加载三组。每轮轮换启动顺序。服务端 `farm-natural` 只连接虚拟玩家，`farm-empty` 保持无人。直接读取原生生成过程的局部生物上限查询，按对象身份核对目标玩家。来源遍历区块和出生区块分列，只有在生成台上出生的史莱姆及其分裂子代计入自然产量。平台外生成单列。自然试验只报告指标与证据完整度。

离线客户端缺少营火烟雾贴图，首轮在 `CampfireSmokeParticle` 创建粒子时中断。只有同时指定 `fabric.client.gametest` 和 `rsl.mode=farm-client` 的测试客户端跳过营火方块实体的烟雾粒子绘制。服务端营火伤害、生成、实体更新、掉落和物品转运继续执行。

以下命令在相同候选和世界种子下比较两个挂机位置。每轮改变世界随机源的试验种子。各组均从新世界开始，其他原版随机源仍由游戏管理。每批的输入文件与输出文件分开。

```powershell
foreach ($seed in 1,2) {
    foreach ($x in 8,12) {
        $trial = (New-Item -ItemType Directory -Path ".lab/farm-example/inputs/x$x-$seed" -Force).FullName
        Copy-Item -LiteralPath "$inputDir/profile.json","$inputDir/candidate.rsbp" -Destination $trial
        @{ trialSeed=$seed; afkX=$x; window=3600 } | ConvertTo-Json | Set-Content -LiteralPath "$trial/farm.json" -Encoding UTF8
        pwsh -File scripts/Run-World.ps1 -Offline -Results $results -Id "x$x-$seed" -Mode farm-natural -InputPath $trial
    }
}
```

离线运行 `dev.rsl.farm.FarmCheck <报告路径> <结果目录>...`。类路径包含 rsl-sim、rsl-core 和 Gson。按目标档案、玩家组、世界种子、场地、观测长度、候选和挂机点分组。同组同试验种子的重复记录只占一个统计样本。输出每 72,000 游戏刻的首次到箱区间、均值、中位数、90 分位数、总体标准差、有效轮数及零产轮次。不同挂机点按相同试验种子配对，逐轮保存差值。A05 汇总检查产量统计路径及对照覆盖。产量本身只按事先给定的指标和阈值判定。
