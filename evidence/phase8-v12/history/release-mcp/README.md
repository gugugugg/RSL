# A05 与 A06 的 MCP 交付包复验

使用 `terminal-mcp` 的隔离副本，发行标记为 `v1.2-stage8`，语义修订为 `rsl-1.0-draft.2`。JDK 25，Minecraft Java 26.4.1。脚本为每组新建工作目录和 `RSL_STATE_HOME`。下文编号对应仓库中的验收项，`gt` 是游戏刻。

## 新包的原生世界

[10 份原生记录](records.zip)与[运行索引](results.json)按运行号一一对应。6 份通过，1 份改变输入后的分支失败，1 份截短投料试验证据不足，2 份自然组仅测量。迁移归档后，通过 [MCP 重判](rejudge.json)核对全部 10 份原始观测，判定与各项检查均一致。另复算了 [3 组父子比较、2 组统计](bundle.json)。

### 受控物流与掉落

两份试验都以 `DockCart` 装载 16 件纸，再向同一台矿车的第 0 槽注入 8 件。两组的设计号与工程修订相同，候选号和测试规格各自独立。[满程与截短两组的账目](controlled.json)分别由 50、19 条物品事件得出，均没有采集缺口。

| 案例与运行号前缀 | 结束时刻 | 实际结果 |
|---|---|---|
| `Manifest` · `90bf9f0b` | 193gt | 入箱 24 件，系统净增 8 件，新货送达 8 件，在途 0，判定通过 |
| `Truncated` · `dc14a47f` | 66gt | 入箱 8 件，系统净增 8 件。新货已到与在途各自的可能范围为 0 至 8 件。判定 `INCONCLUSIVE`，诊断为 `MIXED_HISTORIES` |
| `Split` · `c4983e0b` | 119gt | 第 44 刻产生两个子体，第 45 刻按各自 UUID 分别结算 1、2 件黏液球。两项检查通过，采集无缺口 |

第一版的分裂样本有四个子体，本轮有两个。按实际出生的实体分别追踪掉落归属，保留每次的随机差异。

### 自然采样

[两份样本](natural.json)均按预定窗口完成。世界种子为 0，试验种子分别为 852、853。生存模式的脚本玩家 `witness` 位于 (232.5,36,296.5)。每次先准备 40 刻，再观察 1800 刻。两轮的实际参与时长和挂机时长各为 1800 刻。

| 试验种子 | 运行号前缀 | 目标区自然生成 | 新生掉落 | 首次送达 |
|---|---|---|---|---|
| 852 | `bb076559` | 0 | 0 | 0 |
| 853 | `0908930b` | 0 | 0 | 0 |

本轮 2 份样本均有效，零产量样本 2 份，无排除项。没有自然出生可供检验收集率。第一版同一计划的两份记录分别首次送达 0、4 件，后一轮有 2 个目标实体自然出生。[复算结果](review/bundle.json)保留在旧包记录中，未参与本轮均值。

### 同一动作前边界的恢复与分支

从 `Crown` 的第 2 刻动作前切入。[恢复记录](recovery.json)列出每份子运行的实际应用状态、比较结论及第一个差异。父子各推进 53 刻。L3 会重新运行到指定边界、校验并安装快照，再继续执行本刻动作。

| 运行号前缀 | 验收 | 快照与历史 |
|---|---|---|
| `99bcb942` | 通过 | 父记录有两条还剩 4 刻的中继器计划刻，顺序为 0、1。两处容器各有 15 件和 1 件海晶碎片，另一组 5 件紫水晶碎片正下落 |
| `ba649854` | 通过 | L3，确实安装快照，完整轨迹相同。第 6 刻的第 11、14 号事件依次调度北路与南路，后续分别点亮两盏灯 |
| `749b2ca1` | 断言失败 | L3，前缀相同。第 2 刻第 9 号动作是首差，端口 `two` 从原定的 15 降至 0 改为维持 15。子运行保存独立的诊断规格与失败结论 |
| `d6a6b462` | 通过 | L2，快照副本缺少 `blockTicks`，拒绝安装并给出 `SNAPSHOT_GAP`。按底本重跑后完整轨迹相同 |

检查时将恢复级别和机器断言分开。快照应用成功且分叉以前一致，只能证明分叉点可用。分叉后的新输入改变了试验结果。

### 跨维度投料与重载

双向传送的运行号前缀为 `238d496c`，判定通过。主世界的 `dispatch` 和下界的 `landing` 分区都挂在 (−14,100,−14)。候选的两端各有 10 个门框格和 6 个内部格。[安装、区块与到达记录](portal.json)按维度保存落点。第 24 刻对两端发出卸载请求，主世界第 25 刻生效，下界第 377 刻才生效。第 378 刻重新加载，两端在第 381 刻恢复实体推进。

| 穿越实体的 UUID 前缀 | 起点 → 终点 | 投入 → 到达 | 实物 |
|---|---|---|---|
| `9407c0ac` | 主世界 → 下界 | 4gt → 6gt | 3 件绿宝石 |
| `88a3fa7d` | 下界 → 主世界 | 382gt → 384gt | 5 件红石粉 |
| `812c9def` | 主世界 → 下界 | 382gt → 384gt | 7 件石英 |

重载后同刻投入的两组物品均落在 (−12,101,−13)，所属维度不同。每个实体的配对、进门、离开和到达四个事件与实际跨维记录共用同一 UUID。

## 旧记录在新包上的离线复核

| 原始记录 | 复核依据与结论 |
|---|---|
| [第一版物流、农场与恢复归档](../release-01/records.zip) | [通过 MCP 重判 31 份观测](review/rejudge.json)。状态、断言、指标、诊断、未执行和未覆盖项均一致。保留原运行号、规格修订与分支。通过 15 份，失败 6 份，证据不足 3 份，纯测量 7 份。 |
| 同一归档中的时间与统计证据 | [历史与统计](review/bundle.json) 在目录迁移后重读全部 31 份，逐一核对 6 组父子比较和 5 份统计计划。交换两条中继器计划刻的原始反例仍在第 6 刻出现首差。旧的未固定天气样例保留 L2。 |
| [第一版原生跨维度记录](../../native/terminal.zip) | [复判](review/portal-replay.json) 中双端转运、重载后双向运输均通过，干扰门案例失败。[按实体核对路径](review/portal-identities.json) 显示干扰门实际接收点为 (−2,101,−2)，目标门接触点为 (−13,101,−13)。 |
| [早期工程观测](../records/) | [历史重读](review/readback.json) 覆盖旧分支、边界、坐标、配对统计和快照可用性。[两种传输](review/transports.json) 中 SDK 的标准流服务和 MCP 都在缺少底本时保留 L1，联合归因失败，均值范围为 4 至 8。 |
| 受控输入 | [17 组物品流水和 18 组统计](review/audit.json) 覆盖合堆、转化、自然零产和配对区间。[结算窗口](review/windows.json) 由真实流水的改时副本检查进入、死亡、结算、漏收与未覆盖等情形。 |

第一版的失败中有 3 个实际掉落后未到指定箱的 `LiveWrong`、1 个错误筛选、1 个初始就在区域内的实体和 1 个改变输入的分支。全无掉落、截短合堆与无法确定的后续控制量各 1 次，均保留证据不足。这些是原采集当时的结果，本轮离线复核不增加自然采样数。

## 复核命令

在仓库根目录的 PowerShell 7 指定 `$kit` 为解压后的独立副本。将 `$tag` 换成未使用过的名字。旧记录核对无需启动游戏。

```powershell
$kit = '.lab/phase8-v12/history/mcp'
$tag = 'checkMcp'
$ev = 'evidence/phase8-v12/history'
$native = 'evidence/phase8-v12/native'
$lab = '.lab/phase8-v12/history'
python -B "$ev/rejudge.py" --release $kit --archive "$ev/release-mcp/records.zip" --id "newJudge-$tag"
python -B "$ev/bundle.py" --release $kit --archive "$ev/release-mcp/records.zip" --id "newBundle-$tag"
python -B "$ev/rejudge.py" --release $kit --archive "$ev/release-01/records.zip" --id "oldJudge-$tag"
python -B "$ev/bundle.py" --release $kit --archive "$ev/release-01/records.zip" --id "oldBundle-$tag"
foreach ($name in 'windows','readback','transports','audit') {
    python -B "$ev/$name.py" --release $kit --id "$name-$tag"
}
python -B "$native/run_native.py" replay --kit $kit --records "$native/terminal.zip" --out "$lab/portal-$tag" linked02 bothways01 decoy01
python -B "$native/audit_records.py" --records "$native/terminal.zip" --out "$lab/portal-$tag/identities.json" --groups portalIdentity decoyLocation
```

在已备好离线引擎的仓库中逐组新跑。排队脚本位于本机工作区。独立运行时可去掉命令中的 `$lane`，按[离线引擎说明](../../../../docs/engine.md)设好运行环境。每轮都使用各自的工程副本。

```powershell
$lane = '.lab/phase8-v12/lane.py'
python -B $lane "$ev/native.py" --release $kit --id "cargo-$tag" --sections minecart split
python -B $lane "$ev/mcp_restore.py" --release $kit --id "restore-$tag"
python -B $lane "$ev/linked.py" --release $kit --id "linked-$tag"
```

第二组为工程副本的 `Dock` 环境显式加入晴天、固定时刻 6000 以及关闭天气和昼夜循环。用命令行启动带检查点的父运行，后续使用同包 Python SDK 的 MCP 模式。每次请求都通过 `job_status` 等待结束并取 `job_result`，将快照能否应用、前缀是否一致和子运行验收结果分开检查。缺项只从外部输入的快照副本去掉 `blockTicks`，原记录保持完整。

第三组复用[双向传送源文件](../../native/projects/returning/src/relay.rsl)。查选门和到达时均以目标维度的同一扇门内部为准。门内有两列可落脚点，寻门时选中的格和实体到达时所占的格可能不同。自然组在开跑前写入两份独立试验的种子及窗口，按原始自然生成、子体身份、掉落和首次送达分别计数。
