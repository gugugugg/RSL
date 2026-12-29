# R106 数值、范围与量纲复核

按 [v1.2 总体设计第 3 章](../../../RSL-总体设计方案-v1.2.md) 与 [R106](../../../RSL-v1.2-开发任务清单.md#R106) 核对。使用 Temurin 25.0.2+10 和 Python 3.12.8 隔离编译当前工作区源码，293 项数值与集合检查、77 项集成检查和 66 项补充检查均符合预期。

## G10

从 [原始复核材料](../../gap-v12/复核材料.zip) 读取三个工程各自的源码、清单和锁文件，使用同一历史档案。实际运行 `compile --project … --json` 后，以 `BlueprintIO.read` 读取两份生成的 `candidate.rsbp`。

| 工程 | `x: Int8` 的加法 | 命令退出码 | 实际结果 |
| --- | --- | ---: | --- |
| int8 | `x + x` | 2 | 第 3 行第 35 列报 200 超出 Int8 |
| widen | `(x as Int) + x` | 0 | STATIC_OK，回读到一块玻璃 |
| widenBoth | `(x as Int) + (x as Int)` | 0 | STATIC_OK，回读到一块玻璃 |

[G10.json](G10.json) 保存命令的退出码和响应，蓝图地址改为相对本次复核目录的路径。历史档案为 `rsl-889f8709-e31b-38d7-816f-c1adaa9a13fd`。两次成功编译都保留旧锁缺少语义修订号的提示，以及玻璃支撑规则待检查的记录。

## 其余实测

- [NumericCases.java](NumericCases.java) 和 [原始输出](NumericCases.txt) 覆盖有符号与无符号整数、正负除余、幂、移位、Float32 直接舍入、精确比值舍入、分数刻、量纲、范围、集合顺序与 JSON 往返。其中 160 项来自 2 位与 3 位操作数全部 32 种组合，分别核对扩位加法、乘法、截断、饱和和进位。
- [GenerationCases.java](GenerationCases.java) 和 [原始输出](GenerationCases.txt) 包括两次 G10 蓝图回读、55 个编译案例、两组驱动时刻与 18 个固化断言。普通生成案例读取方块或核对错误。中继器的 4gt、6gt 分别写为 2、3 档，`10gt / 2` 在放置时被拒绝。`wait 1gt / 2` 无法生成整刻动作，两份半刻相加后驱动落在第 0 和第 1 游戏刻。
- 固化断言从实际测试台生成，经过 `Scenario` 的 JSON 写入与回读，再由 `ValueProgram` 计算。直接比较与先绑定再比较的 `1.1 == 1.9` 均为假。其他断言检查浮点、分数刻、短路、进位、逆序切片、元组键、时长范围、集合变换以及泛型函数的类型和长度实参。这组复核只运行纯表达式，未使用游戏观测，也未求解布局约束。

## 独立审查后的静态回归

[StaticCases.java](StaticCases.java) 通过 `RslCompiler.compile`、`compileTest` 和 `Eval.eval` 复现 [R105](../../../RSL-v1.2-开发任务清单.md#R105)、[R107](../../../RSL-v1.2-开发任务清单.md#R107)、[R108](../../../RSL-v1.2-开发任务清单.md#R108) 审查发现的问题。[原始输出](StaticCases.txt) 记录诊断及行列、实际格位、推断类型、通道数或生成的断言条数。

| 组别 | 项数 | 核对结果 |
| --- | ---: | --- |
| 已知范围和短路 | 13 | 未选分支中的 `Int8 = 200`、显式和推断得到的 `PositiveInt = 0`、超出已具体化范围的缺省值均拒绝。跳过除零、定宽加法溢出的分支可编译，执行加法时在运算处报错 |
| 可达返回路径 | 7 | 正长度数组、已知非空区间和显式逆序区间中必定返回的函数通过。空集合或次数未知且无后续返回的函数报 `MISSING_RETURN` |
| 嵌套字面量 | 8 | 数组、元组和 Optional 中的字面量按其他实参确定的类型检查，保留越界元素的位置 |
| [F26](../../gap-v12/条款对照.md#F26) 同组类型推断 | 18 | 给定 `f: Float32`，`[1,0.25,f]` 与 `[f,1,0.25]` 都推断为 `Array<Float32,3>`。交换泛型实参内的元素顺序及 match 各臂的书写顺序，精度保持一致。另核对元组、变体、列表、集合、映射、外层目标、默认精度和有损转换 |
| 线路下标与移位 | 7 | 三位载荷下，命名常量和字面量 3 同样被拒绝。改为 2 后，按输入输出位数回读 5 条或 7 条通道 |
| 试验阶段 | 13 | 直接、跨函数、缺省参数、按条件赋值、数组及记录传播到编译期常量的观测值均被拒绝。传入普通值、绑定为 let 或独立于观测的常量都通过 |

## 复核

在工程根目录运行以下命令，参数指向 JDK 25 的安装目录。

```powershell
python evidence/phase1-v12/numbers/recheck.py 'C:/Program Files/Eclipse Adoptium/jdk-25.0.2.10-hotspot'
```

[recheck.py](recheck.py) 在 `.lab/phase1-v12/numbers/recheck-*` 新建目录，编译 core、compiler、sim、tools 及本目录的三个 Java 文件。发行目录仅提供 Gson、注解依赖和历史 `examples/twin/profiles/lab-fabric.json`，补充线路案例使用[本阶段校准档案](../calibration/profile/profile.json)。脚本打印工作目录，保留本次输出和生成的蓝图。新分配的候选 ID 每次会变化，脚本在内存中按工程名对应这些 ID，再比较四份存档。

## 两级总延时与相等约束

[DelayPair](physical/src/bank.rsl) 用两层有限循环枚举合法的 1 到 4 挡。两级之和必须等于参数 `total`。`equal` 为真时还要求同档。源程序只枚举前级不大于后级的组合，保留最后一个可用解。没有组合时在第 18 行的 `require found` 报冲突。这是对显式 RSL 程序的编译与物理回读，自动调档优化不在本项验证范围内。

[五次编译记录](physical/observations.json)中，总计 10gt 允许 2、3 挡，同样的总和加同档限制后无解。8gt 同档得到 2、2 挡，14gt 得到 3、4 挡，5gt 无解。三个成功候选保存在同目录。复跑时把 [工程](physical) 复制到一个新目录，按 `rsl.toml` 所写的相对路径放入[阶段目标档案](../calibration/profile/profile.json)，使用 `compile --project <目录> --parameters @<参数文件>`。参数文件可写为 `{"total":"10gt","equal":true}`。

