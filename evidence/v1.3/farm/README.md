# 农场参与、到箱与配对复核

首个整合包 `kit01` 在独立工程和新世界执行了 7 场 Java 版 26.4.1 原生服务端试验。清单使用 `rsl-1.0-draft.3`。全部玩家为服务端虚拟主体。世界种子 0，试验随机序列 851，主世界，困难，模拟距离 6。下列统计来自源码离线读取这 7 份原件。修复了跨编译编号比较与固定窗在途读数，未增加原生运行次数。

第二个整合包 `kit02` 又执行了跨区块塔和受控纸件试验，合计 9 场。两次均用独立工程编译冻结计划、调用 `sim_run`，再由当前源码复判成员报告。下文标出的离线对照均不增加原生样本。

`kit05` 增加双人归责、进入区域和整桶收集三场原生试验，累计 12 场。每次独立冻结并串行运行。复判早期 `draft.3` 时有两处不能沿用。首包双人试验的成员报告未执行冻结的全程承诺，复判为 `REPORT_REJUDGE_MISMATCH_metrics`。首包综合塔缺少容器实例和盘点区间，当前正式统计为 `MISSING_TARGET_OBSERVATION`。下面保留原运行的读数，现行正式口径见 `kit05` 的同类试验。

## F1 逐人核对生成判定

史莱姆试验安装于 `(224, 4, 288)`，目标区块 `(14, 18)`。预热 40 刻后核对 32 刻。站位的 Y、Z 分别为 11 和 264.5。

| 原生运行 | 实际观测 | 统计结果 |
| --- | --- | --- |
| `run-8efa0d26-d3be-4920-869e-422aedaa0055` | 生存者由 X=232 移至 231，在位 0 刻、参与 32 刻。旁观者在 X=233，在位 32 刻、参与 0 刻 | 冻结条件要求同一人全程在位并参与，归责场地，`FAIL / NO_SINGLE_OBSERVER` |
| `run-99a71593-3c63-4602-8937-364b95844ecf` | 两名生存者各具资格 32 刻。第一人 `NOT_SELECTED`，第二人实际参与 32 刻 | 未要求全程参与，实测零出生计入 1 个有效样本，阈值 ≥0 通过 |
| `run-da54b40e-53e4-44c3-aecf-30d5d6949e06` | 无玩家，仅有 `CHUNK_ONLY`。目标已加载、方块和实体可更新 | 指定的 `keeper` 缺证，`UNKNOWN`，依赖它的断言与统计均为 `INCONCLUSIVE` |
| `run-3b0ef744-58f7-4684-9949-cc3d202f63b0` | 仅旁观者，`INELIGIBLE`，无掉落 | 必验收集路径未覆盖，`NO_DROPS`，比例无定义 |

[`kit05` 双人复测](dual-kit05.json)的原生编号为 `run-d59962b0-39b1-4839-8b58-0540b72bce11`。保持上述两人站位与 32 刻窗口，在脚本中检查 `expect rate(group) >= 0`。计数本身为 `PASS`。实际参与的 `keeper` 在位 0 刻，旁观者 `second` 参与 0 刻。该组条件范围为 `FROZEN_SAMPLE`，成员和汇总均判 `FAIL`，原因为 `NO_SINGLE_OBSERVER`，归责 `site`。该场没有符合条件的有效样本。

`kit02` 的 `run-889e9b23-59ff-4d9f-b77e-906088ec2e93` 把综合塔移到 `(328, 6, 328)`，只订阅局部 `[2..=7, 28..=35, 4..=7]`。4000 刻内，落在区块 `(20,20)` 的 18 个出生中，10 个由本区块发起。另 8 个的实际起点与时间如下。

| 发起区块 | 刻数及对应出生数 | 同一玩家的判定 |
| --- | --- | --- |
| `(20,21)` | 第 274 刻 3 个，第 2571 刻 1 个 | 两刻均 `PARTICIPATED` |
| `(21,20)` | 第 2901 刻 2 个，第 3902 刻 2 个 | 两刻均 `PARTICIPATED` |

离线只移除第 274 刻发起区块的记录，落点记录仍完整，参与证据从 4000 刻降为 3999 刻，条件转为 `UNKNOWN`。另对离线副本替换玩家 UUID 或移除生物上限判定，结果均为缺证。模拟主体离线，机器负责时为 `FAIL`，脚本负责时为 `ERROR`。模拟目标已加载、无更新且未参与，实得参与刻数为 0。

## F2 产量窗与截止刻

综合塔位于区块 `(20, 20)`，玩家在 `(328, 7, 317.5)`。在同一区域订阅苦力怕、骷髅、僵尸和蜘蛛，正文 4300 刻。

[`kit05` 整桶收集](tower-kit05.json)的原生编号为 `run-a8ee36f1-4e10-4d1c-8fac-3c68ab26f60e`。按完整持有者 `main@7,1,0` 和 `main@8,1,0` 的并集统计。两个容器实例各有 27 槽，均从 `pre(0)` 盘点至 `post(4300)`。原件有 1424 笔物流、2379 个操作、0 个物流缺口。

| 核对范围 | 结果 |
| --- | --- |
| `pre(4000)`，序号 16855 | 58 个自然出生，55 次结算，3 个未见结算。62 件掉落均已首次送达，在途 0 件 |
| 同一截点的桶内存量 | 火药 32、箭 14、骨头 9、线 7、红石 6，合计 68 件 |
| 各批掉落后 300 刻的 `post`，最迟 4004 | 按期送达 62 件，收集率 [1, 1]。计划阈值为 ≥0，1 个有效原生试次，`PASS` |
| [发射器同槽换桶](tower-kit05-pairs.json) | 截产前 25 组，每组 36 机位，900 对。正文 27 组，972 对，其中放水 504、回收 468。逐对核实同一容器实例、机位、槽位、物品组件、转换与发射序号 |

[`kit05` 进入区域](entry-kit05.json)的原生编号为 `run-372e415d-795f-4903-a751-17d433238e75`。仅在计划指定入口 `main[2..=13,4,1..=3]`，判据为 `point`，原生监听完整覆盖 4300 刻。到 `pre(4000)` 的序号 17012 有 67 个出生，50 个不同实体从外部进入。按身份和首次进入序号重数为 50，与正式指标一致。61 个实体完成结算，产生 70 件掉落。此场只把两只木桶的末槽列为目标，`#26` 实测为空。另用同一原件查 `#27` 或拼错的分区，均为 `MISSING_TARGET_OBSERVATION`。

首包 `kit01` 的 `run-89b1c480-f924-4e80-bbef-ae888790730f` 使用同一整桶计划。其原始时序和物品变化如下。

| 时点 | 观测 |
| --- | --- |
| `pre(4000)` | 74 个自然出生，57 次结算，17 个未见结算。该批掉落 65 件，首达 62 件，在途 3 件，目标总库存 68 件 |
| 各批掉落后第 300 刻的 `post`，最迟 4285 | 65 件均按期送达，收集率 65/65，固定窗首达仍为 62 |

独立按原始事件的目标槽位增减复核，68 件中含红石 6 件。旧版综合塔 `run-6056f5d2-7db2-4c25-b21a-963bacb3dfd7` 的压缩原件另有 91 个自然出生、79 次结算、93 件掉落，桶内 89 件、地面实体 4 件。另 12 个出生只记未见结算。旧版数据只用于数量核对。

`kit02` 的 `run-d2bd37e9-19d8-40f7-a76b-3de98e1e222e` 在矿车中已有 16 张纸时注入 8 张，等待 200 刻后检查木桶。同一试次还订阅了无人自然生成。冻结计划查询钻石首次送达，结果为 0，独立的纸件转运不受玩家缺证影响。对同一原件改作纸件测量，第 1、100、200 刻分别得到 0、[0, 8]、8，均未另计样本。

[`kit06` 末存复核](target-kit06.json)通过 SDK 离线读取同一纸件原件。对木桶 `main@1,0,1` 和未单独订阅到箱流的漏斗 `main@1,1,1` 分别查询 `targetEnding`，得到 24 和 0。两处均有原生盘点，归为受控组。改查 `main@1,1,2` 缺少目标证据。指定漏斗且另要求全程挂机时，玩家条件为 `UNKNOWN`。这些另拟的计划只读测量结果，不能凭事后设定的阈值验收。

同一包重跑下文 66 项离线对照，增加 6 项槽位反例。漏掉非空期末库存对应的流水、第一笔槽位变动前的数量无来源、截止后首次读回与截止数冲突、目标战利品箱未开，均不报零库存。截止时有 5 件、同刻之后转走 2 件，仍读到 5。只有无关容器未开时，可以确认目标槽为空。另复判三场 `kit05` 和两场 `kit02` 原计划，结果均与原判一致。

另一组[离线边界复算](../flow/replay.py)以 3799 刻起算。4050、4099、4100 刻送达的三种记录，固定窗首达均为 0，按时件数依次为 1、1、0。缺少 4099 刻的截止证据时结论不确定。相容历史分别收 1 掉 1、收 2 掉 2 时，比例上下界均为 1。

## F3 单独改变站位

沿用史莱姆试验，预热 40 刻，固定产量窗 720 刻，正文另留 300 刻。[冻结计划](pair-plan.json)只改变 `afk`，要求 `keeper` 全程在位，考察左侧是否严格更高。

| 运行 | X | 原生判定时间区间 | 参与刻数 | 自然出生 |
| --- | ---: | --- | ---: | ---: |
| `run-a3068ad8-8108-495e-879a-b21a9d02e085` | 232 | 2790–3509 | 720 | 1 |
| `run-b3797912-adfa-4c84-86e8-f5ff6a340971` | 231 | 1324–2043 | 720 | 2 |

两个原生样本构成一对。左减右为 −1，结论 `FAIL`。再次提交左侧的便携导入副本，得到 `DUPLICATE_RECORD`，仍为两个样本、一对。仅有左侧时为 `MISSING_SAMPLE`。事后反转阈值为 `FROZEN_SAMPLING_PLAN_MISMATCH`。手填两侧数据为 `SELF_REPORTED_SAMPLE`，有效原生样本为 0。后三项均为 `INCONCLUSIVE`。

`kit05` 对上述配对及 `draft.2` 统计样例复核通过。进入区域的试验预定了样本序号 999，实测仍为 50 个实体。通过 SDK 分别提交 `metric=ordinal`、`count` 取 `ordinal`、`rate` 取 `ending`，三次编译均返回 `FARM_METRIC`。在纸件原件上指定自然史莱姆来源得到 `MISSING_NATURAL_SOURCE`。对左侧史莱姆试次用第 0 组取结算掉落、第 1 组取自然首达，均实测为 0。

[66 项离线对照](offline-kit05.json)包含指标及单位、纸件流水的通配查询、原生史莱姆试次重判和构造的监听、槽位、掉落及责任条件。布尔值表示相应字段能否读到。缺失掉落流水时不能确认掉落量。已观测一件掉落而缺少送达截止刻时，分母仍为 [1, 1]。

离线对照另核对了以下结果。

| 改动 | 读回 |
| --- | --- |
| 720 刻窗口起点从 0 改为 100 | `WINDOW_MISMATCH` |
| 两边世界种子不同且未声明为变量 | `PAIR_MISMATCH_worldSeed` |
| 双方同时缺少随机序列 | `MISSING_PAIR_KEY_randomSeries` |
| 左 [1,3]，右 [2,4]，要求左侧更高 | 差值 [−3,1]，`INCONCLUSIVE` |
| 先手填 9999，再提交同编号同试次的原件 | 取原件 1，手填项列入 `excluded` |
| 分别篡改报告值、观察副本、运行档案或加入分支标记 | 四组均为 0 个可用原生样本 |

在仓库根目录执行下列命令可复算 `kit05` 换桶配对并独立检查入口前后坐标。若保留了该次整桶试验的 `observations.json`，将环境变量 `RSL_TOWER_OBSERVATIONS` 设为它的路径，可逐项重建整桶换桶索引。

```powershell
@'
import json, math, os, sys
from pathlib import Path
sys.path.insert(0, 'evidence/v1.3/native')
from tower import extract, check_tower
base = Path('evidence/v1.3/farm')
def read(path):
    return json.loads(path.read_text(encoding='utf-8'))
pairs = read(base / 'tower-kit05-pairs.json')
check_tower(pairs)
assert [len(g['pairs']) for g in pairs['groups'] if g['gt'] < 4000] == [36] * 25
if os.getenv('RSL_TOWER_OBSERVATIONS'):
    assert extract(read(Path(os.environ['RSL_TOWER_OBSERVATIONS']))) == pairs
data = read(base / 'entry-kit05.json')
def inside(point):
    x, y, z = map(math.floor, point)
    return 322 <= x <= 333 and y == 10 and 321 <= z <= 323
entries = data['firstEntries']
assert all(not inside(e['before']) and inside(e['point']) for e in entries)
assert len({e['uuid'] for e in entries}) == data['metrics']['entered'] == 50
'@ | python -B -
```

按[统计接口](../../../docs/farm.md)运行同类试验。复核原件时，将下例的两个变量赋为原始成员报告路径，在工程根目录执行。

```powershell
$request = @{
    plan = Get-Content -Raw -Encoding utf8 evidence/v1.3/farm/pair-plan.json | ConvertFrom-Json
    samples = @(
        @{id='left'; trial='default'; report=$left}
        @{id='right'; trial='default'; report=$right}
    )
}
$request | ConvertTo-Json -Depth 20 | Set-Content -Encoding utf8 farm-review.json
.\rsl.bat api farm_statistics '@farm-review.json' --json
```
