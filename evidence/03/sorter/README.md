# A05 中的分类器实测

[源工程](../../../examples/sorter/src/sorter.rsl) 用 `std.logistics.FilterHopper` 预装 41 个黏液球和四根分槽木棍。上层漏斗将滤斗未接收的物品向西送进旁路桶。滤斗比较器前的第三段粉线只在强度升到 3 时接通中继器，回路熄灭火把并解锁下层漏斗。最下层漏斗将物品送进目标桶。此配方的输入不含填槽用的木棍。

## 在世界中观察到的结果

Fabric 26.4.1 独立服务端加载 [36 格蓝图](candidate.rsbp)，按蓝图安装方块及滤斗初态。预热 24gt 后，仅向输入桶按槽位放入 8 球、5 泥土、5 球和 7 圆石。之后由原版红石、漏斗和容器自行运行，采集从 0 到 280gt 的 281 个边界。

| 物品 | 输入 | 目标桶 | 旁路桶 | 首次到对应出口 |
|---|---:|---:|---:|---:|
| 黏液球 | 13 | 13 | 0 | 15gt |
| 泥土 | 5 | 0 | 5 | 73gt |
| 圆石 | 7 | 0 | 7 | 153gt |

[独立判定](sorter-check.json) 为 `PASS`。七个容器逐刻合计守恒，五个过滤槽在结束时恢复初态。比较器输出端第一格粉线实测强度为 2 和 3，下层漏斗共解锁 100gt。

[物理层](ir/physical.json) 从实跑的蓝图回读。[布局层](ir/layout.json) 的放置语句、结构层与逻辑层来自同源复编。已核对设计号、分区、格位、方块状态、源码来源、实体与方块实体均一致。

分类按品种和净量判定。黏液球与原来的 41 个同类物品混堆后，[物品流水](../../../rsl-sim/src/main/java/dev/rsl/farm/BatchLedger.java) 能确认的本批首次到箱量为 0 至 13，来源结论为 `INCONCLUSIVE`。泥土与圆石没有旧库存，两批均能确认全数到箱。每刻末的[库存记录](sorter.json)给出各容器物品数和红石状态，事件序号表示记录顺序。

## 复验

在项目根目录使用已装 JDK 25 和本地构建的工具。以下命令只读已有跟踪文件并重新计算判定。若使用发行目录中的工具，按实际位置替换类路径。

```powershell
java -cp 'rsl-tools/build/install/rsl/lib/*' dev.rsl.sorter.SorterCheck evidence/03/sorter/sorter.json
```

重新做整次实验时，脚本使用单独的游戏目录和新的运行号。服务端读取本目录的蓝图与版本档案。

```powershell
$id = 'sorter-' + (Get-Date -Format yyyyMMdd-HHmmssfff)
pwsh -File scripts/Run-World.ps1 -Offline -Results .lab/sorter-review -Id $id -Mode sorter -InputPath evidence/03/sorter
java -cp 'rsl-tools/build/install/rsl/lib/*' dev.rsl.sorter.SorterCheck ".lab/sorter-review/$id/sorter.json"
```

原始执行信息见 [execution.json](execution.json) 和 [GameTest 记录](gametest.xml)。分类判定由 [SorterCheck](../../../rsl-sim/src/main/java/dev/rsl/sorter/SorterCheck.java) 独立回读。
