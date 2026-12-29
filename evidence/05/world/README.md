# 独立世界和场地实测

运行环境为 Minecraft Java Edition 26.4.1 的独立 Fabric GameTestServer。每个运行号使用新的 JVM、世界目录和输出目录。存档来源只用本次创建并停服的实验世界。运行记录中的绝对路径指向当次工作区，复验时按下面的步骤重新生成。

部分场景从同一份早期参考输入手工构造。修改挂点、动作和世界来源时保留了模板上的规格编号，`void1` 与 `seed2` 还通过外部参数选择种子。区分这些机制实验时请使用各自的运行号、输入目录和 `world.json`。冻结规格一致性的独立验证见[发行候选对照](../../02/release/verification.json)。

## 结果

| 运行号 | 录得的事实 |
| --- | --- |
| `void1`、`seed2` | 分别以 821 创建空主世界、以 9284 创建原生种子世界。读数见各自的 `observations.json`。用同一 TwinDelay 候选，试验计划将挂点移至 (6200,220,6200)。 |
| `actors2` | 区块由原生机制维持。Jade 和 Flint 的 UUID、位置、模式与库存分别记录。两名玩家各操作一次中继器，延时依次为 1、2、3。重置后再次从 1 开始。4 个区块的高度、实际维度与群系均满足要求。昼光条件未核实，假设单列，场地结论为 `UNKNOWN`。 |
| `conflict1` | 预期拒绝。3 组允许群系两两有交集，整体为空。`site.json` 给出相交区域与来源 A、B、C。GameTest 运行失败，未安装候选。 |
| `named1` | 源码中的 `spawnZone` 落入主世界 (317,370) 区块，原生检查确认是史莱姆区块。两例在 0 gt 注入 1 只史莱姆、4 枚绿宝石，箱内物品数从 23 变为 27。首例结束后清理阶段再注入 1 枚钻石并等待 2 gt，下一例从 23 件重新开始。 |
| `copy3` | 读取停服的 `actors2` 副本。在新装置以外的原始位置读回 23 件物品和 1 辆漏斗矿车。 |
| `overlay4` | 在 `void1` 的副本中用 `actors2` 的主世界 Anvil 区域 (12,12) 覆盖，保留区域来源。开服前从副本内原始记录读到箱子、漏斗矿车及计划刻表，坐标 (600,600) 缺少区块与实体记录。开服后在原位置再次核对库存与实体。 |
| `space1` | 直接编译 `examples/space` 的 `TrialLoad`。桶在 (20,80,-20)，初始槽 0 有 8 个黏液球且堆叠上限为 16，槽 26 有 16 个雪球。第 0 gt 向槽 1 注入 4 枚绿宝石。矿车位置 (-15.75,84,5.5)，速度 (-1,0,0)。这是无断言的测量用例。 |

`source-check.json` 对照 `overlay4`、`copy3` 两次运行前后两个来源世界的 67 个文件，相对路径、大小和最后写入时间均无变化。两次运行分别在第 0 gt 释放新装置区块 (516,516)，第 2 gt 检查到已卸载，第 100 gt 申请重载。方块和实体活动分别于第 105 和 106 gt 恢复。卸载期间 `spatialSamples` 记录 `loaded=false`，不填物品数量。第 130 gt 新装置仍有 23 件库存和 1 辆矿车。

## 在空目录复验

从项目根目录运行。JDK 25 和 Fabric 离线依赖须已就绪。夹具共用 [A06 的运行档案](../history/profile/profile.json)。`inputs` 同时保存原生运行器使用的蓝图及冻结动作。双玩家、冲突、命名区域和脚本卸载的动作由运行器直接接收 JSON，`space` 用例的动作由 RSL 测试体编译生成。

```powershell
$root = (New-Item -ItemType Directory ".lab/world-check-$([guid]::NewGuid())").FullName
$runs = Join-Path $root 'results'
Copy-Item evidence/05/world/inputs "$root/inputs" -Recurse
foreach ($inputDir in Get-ChildItem "$root/inputs" -Directory) {
    Copy-Item evidence/05/history/profile/profile.json -Destination $inputDir.FullName
}
function Invoke-RslWorldEvidence([string]$id, [string]$sample, [string]$worldPlan) {
    $options = @('-Results',$runs,'-Mode','execute','-Id',$id,'-InputPath',"$root/inputs/$sample",'-Offline')
    if ($worldPlan) { $options += @('-World',$worldPlan) }
    pwsh -File scripts/Run-World.ps1 @options
    if ($LASTEXITCODE) { throw "运行失败 $id" }
}
$void = "$root/inputs/void.json"
Invoke-RslWorldEvidence void1 world-input $void
Invoke-RslWorldEvidence seed2 world-input "$root/inputs/seed.json"
Invoke-RslWorldEvidence actors2 fixture $void
Invoke-RslWorldEvidence named1 named $void
Invoke-RslWorldEvidence space1 space
$base = (Get-Content "$runs/void1/world.json" -Raw | ConvertFrom-Json).directory
$actors = (Get-Content "$runs/actors2/world.json" -Raw | ConvertFrom-Json).directory
$region = @{source=$actors; dimension='minecraft:overworld'; x=12; z=12}
$audit = @(@{dimension='minecraft:overworld'; x=600; z=600},
           @{dimension='minecraft:overworld'; x=388; z=387},
           @{dimension='minecraft:overworld'; x=388; z=388})
@{kind='backup'; source=$base; overlays=@($region); audit=$audit} |
    ConvertTo-Json -Depth 8 | Set-Content "$root/backup.json"
@{kind='copy'; source=$actors; audit=$audit} |
    ConvertTo-Json -Depth 8 | Set-Content "$root/stopped.json"
Invoke-RslWorldEvidence overlay4 transport "$root/backup.json"
Invoke-RslWorldEvidence copy3 transport "$root/stopped.json"
```

负例另跑 `Invoke-RslWorldEvidence conflict1 conflict $void`，预期非零退出。检查 `$runs/conflict1/site.json` 中的 `conflicts[0].rules` 是否保留三处来源。

## 运行记录

- 显式传 `-World` 可选择 `empty`、`seed`、`copy` 和 `backup`。未指定时，普通空夹具沿用 GameTest 默认超平坦场地。带种子或副本的测试计划由启动脚本读取 `conditions.world`。复制和备份均要求来源为停服或一致性副本。按 Anvil 区域整组覆盖 `region`、`entities`、`poi` 及外部区块数据。区域坐标以 32×32 区块为单位。
- `world.json` 的 `dimensionRegions` 统计各维度区域文件。`sourceChunks` 在生成新区块前读取候选所在区块与显式 `audit` 列表，`absentRecords` 表示没有对应原始记录。空区块可能没有实体文件。游戏规则在 `site.json` 的 `rules` 中回读。
- `observations.json` 的 `chunkActivity` 在状态变化时记录加载、强制票、方块活动和实体活动。`loaded` 保持强制票，`native` 安装完成后释放本轮临时强制票，`scripted` 按动作加减票。注入动作、玩家动作、初装、清理和空间观测分别保存在 `injections`、`players`、`initialContentsByTrial`、`teardown` 和 `spatialSamples`。
- 同一运行号内的用例重装候选、初始实体与库存，清除装置内的计划刻和脚本玩家。完整世界重置使用另一个运行号。虚拟玩家的坐标和库存由脚本设置，操作方块通过服务端玩家交互。生成参与另见 [农场实测](../farm/)。
