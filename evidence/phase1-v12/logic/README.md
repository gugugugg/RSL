# R107 信号与位序、R108 逻辑条件核对

2026-12-28 以 JDK 25 单独编译 core、compiler、sim 和 tools 的 115 个 Java 源文件，从隔离目录调用 `dev.rsl.tools.Main`。编译标记为 `v1.2-stage1`，语义修订为 `rsl-1.0-draft.2`。本批编译和复核均使用[校准目录的原生档案](../calibration/profile/profile.json) `rsl-8575b9a3-66c4-3a99-893e-72ce1c72da02`。

## 从工程到蓝图

[工程](project/rsl.toml)的 `check` 通过。以下四个入口均编译成功，逐个使用 `query` 回读蓝图，候选编号和完整公开端口与编译结果一致。[运行记录](raw/runs.json)包含编号和端口数。

| 入口 | 方块数 | 公开端口数 | 核对内容 |
| --- | ---: | ---: | --- |
| [bench.logic.Adder](project/src/bank.rsl) | 43546 | 31 | [编译结果](raw/adder-compile.json)与[门网络](raw/adder-logic.json)包含六个输入位、二十五个输出位和三个逐位选择器 |
| [bench.lanes.Pins](project/src/lanes.rsl) | 32 | 4 | [连接记录](raw/lanes-logic.json)显示镜像后的源通道 2、1 按显式降序切片接入目标位 0、1。另行转出的源通道 1、2 公开为 `entry[0]`、`entry[1]`，Z 坐标分别为 4、2 |
| [bench.store.Pins](project/src/store.rsl) | 1710 | 2 | [寄存器网络](raw/store-logic.json)保留单个 `Signal<Bit>` 名称。两个时序组件经放置和镜像后连接 `first.result` 与 `second.data` |
| [bench.signals.Read](project/src/signals.rsl) | 10 | 5 | [试验计划](raw/panel-scenario.json)将三位数 3 从低位到高位编成强度 15、15、0，再为 `Power` 与 `Bool` 分别生成 7、15 |

## 独立计算

[verify.py](verify.py)仅读取导出的常量、输入和 NAND 节点，按拓扑顺序求值。它检查每个输出位是否唯一齐备，并核对三个选择器的控制线、两臂和对应输出。真臂取三位 `left`，假臂取两位 `right` 补零到三位。对左操作数 0 至 7、右操作数 0 至 3 和两种控制值穷举，共 64 组。

[真值表](raw/truth.csv)保留八项实际值和对应的独立期望值，分别覆盖扩宽和、回绕和、饱和和、进位、低位和、乘积、逆序与选择。64 组的 25 个输出位全部一致，共覆盖 1600 个输出位取值。这里核对的是编译器生成的逻辑、对外接线和驱动计划。游戏内采样与到达时间由原生验证另行记录。

## 带进位加法的元组

上面的算术工程以 `(Bits<3>, Bit)` 显式标注 `addCarry(left, right)` 的结果，经别名读取下标 0 的低位和与下标 1 的进位。两项都进入 64 组核对。

另用 `compile` 运行 [13 份元组源码](raw/tuples.json)。记录保留入口、编译结果、门编号、操作、输入和输出映射。以下两组的门网络及公开输出映射在各自组内逐项一致。

| 写法 | 输出 | 每份方块数 |
| --- | --- | ---: |
| `plainpair` 直接绑定、`typedpair` 标注类型、`aliaspair` 转交别名 | 低位和 | 2088 |
| `pairInline` 直接取成员、`pairNested` 嵌套元组、`pairRebuild` 拆分后重组 | 低位和、进位 | 2234 |

再对选择器两臂分别采用两个加法、静态元组、正反两种顺序的字面量元组和按成员混合的元组。合计 11 个可综合入口各自穷举三位输入的 8 个值和两种控制值，[176 行结果](raw/tuples.csv)与独立计算全部一致。只公开低位和的三个入口在进位列留空。其余两份源码将低位和误标为 `Bits<2>` 或进位误标为 `Bool`，均在第 8 行收到 `TYPE_MISMATCH`。

## F08 逻辑块外的固定格

[固定构建记录](raw/construction.json)保存 32 份源码和入口，其中 20 份成功、12 份按预期拒绝。`beforeFix` 保留修复前的三项对照。原先在 `Joiner` 中增加 `self[0,99,0] = mc.glass`，编译仍报告成功，全部 1824 格与原版相同，最高 Y 为 4，蓝图找不到新增格。

| 情形 | 修复后结果 |
| --- | --- |
| `glass`、`glassAfter` | 写在 `logic` 前后均为 1825 格。`locate` 回读到 `unit` 的玻璃，分别指向第 7 行和第 10 行 |
| `selected`、`unselected`、`generated`、`loop` | 选中才增加一格，未选时保持原状。按常量 2 循环得到 1826 格。线路不能决定构建份数或给 `const` 赋值 |
| `rootBefore`、`rootAfter`、`sameOnlyBefore`、`sameOnlyAfter` | 直接编译根元件或放置子元件时，同一所有者可用 `sameOnly` 共享同种石块。蓝图 `manifest.json` 的 `metadata.shared` 保留手写与综合两份来源 |
| 重叠、替换与边界 | 异物重叠和跨手写格、自动电路的覆盖均报 `CONFLICT`，超出指定尺寸报 `BOUNDS`。普通手写格之间仍可按原策略替换和共享 |
| `counter`、`counterFixed`、`requirement` | 计数器从 318 格变为 319 格。建立、保持、有效等待和最短周期仍分别为 2、2、8、12 游戏刻。环境要求在蓝图中登记一次 |

对照组逐格比较分区、位置、方块和状态。扣除新增玻璃后，组合电路和计数器均与原实物相同。当前路径保留固定格，涉及在同一行为元件内另行放置实例，或要把规格的固定构建带入替代实现时，在对应语句报 `LOGIC_BUILD`。可将实例与接线放到外层组合。

## 复核方式

在仓库根目录运行下列命令。前两条只需 Python 3，可直接复查本批归档。其余命令使用已构建的第一阶段 CLI，读取编译返回的蓝图路径，并将算术入口新生成的 `ir/logic.json` 交给同一脚本核对。

```powershell
python evidence/phase1-v12/logic/verify.py
python evidence/phase1-v12/logic/verify.py --tuples
$project = 'evidence/phase1-v12/logic/project'
.\rsl.bat check --project $project --json
foreach ($entry in 'bench.logic.Adder', 'bench.lanes.Pins', 'bench.store.Pins') {
    $build = .\rsl.bat compile $entry --project $project --json | Out-String | ConvertFrom-Json
    .\rsl.bat query $build.blueprint --project $project --json
    if ($entry -eq 'bench.logic.Adder') {
        python evidence/phase1-v12/logic/verify.py (Join-Path (Split-Path $build.blueprint) 'ir/logic.json')
    }
}
$panel = .\rsl.bat compile --test bench.signals.Read --project $project --json | Out-String | ConvertFrom-Json
.\rsl.bat query $panel.blueprint --project $project --json
```

[单文件记录](raw/checks.json)另保留 24 份源码、入口、状态和错误位置。复核某一条时，复制上述工程清单，在同一层级的独立目录中将清单的 `entry` 改为记录中的入口，仅将该条 `source` 写入 `src/case.rsl`，运行 `check`。复核元组源码时按同样方式放置单文件，改用 `compile`。24 份单文件中 `two`、`lateZero`、`singleBus`、`cascadeLogic`、`validContract` 通过，其余 19 条均按预期拒绝。

- `lateZero` 的生成条件选中有效分支，未选分支不求值。`lateArithmetic` 的条件来自线路，编译器需要展开选择器两臂，因除零被拒。未选分支中的未知名称、越界索引和移位仍由静态检查定位。
- `cascadeLogic` 中每位读取前一位并做异或，切片覆盖了相同的位号，实际依赖沿 0、1、2 顺序展开。`cycle` 的两位互相依赖，`selfMask` 的异或两侧都指向自身，后两者均报告具体的反馈链。

以下 PowerShell 命令在独立工程重跑 F08 的前置玻璃用例。改用 `cases.glassAfter` 可以复查后置写入。其他记录同样使用对应的 `entry` 和 `source` 编译，查询坐标随用例调整。

```powershell
$folder = 'evidence/phase1-v12/logic'
$case = (Get-Content "$folder/raw/construction.json" -Raw -Encoding UTF8 | ConvertFrom-Json).cases.glass
$copy = Join-Path '.lab' ("logic-" + [guid]::NewGuid())
$project = Join-Path $copy 'logic/project'
New-Item -ItemType Directory -Force -Path "$project/src", "$copy/calibration/profile" | Out-Null
Copy-Item -LiteralPath 'evidence/phase1-v12/calibration/profile/profile.json' -Destination "$copy/calibration/profile"
$manifest = Get-Content "$folder/project/rsl.toml" -Raw -Encoding UTF8
$manifest.Replace('bench.logic.Adder',$case.entry) | Set-Content "$project/rsl.toml" -Encoding UTF8
$case.source | Set-Content "$project/src/rack.rsl" -Encoding UTF8 -NoNewline
$build = .\rsl.bat compile $case.entry --project $project --json | Out-String | ConvertFrom-Json
.\rsl.bat locate $build.blueprint --instance unit --pos '0,99,0' --json
```

