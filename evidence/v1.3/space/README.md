# S1–S3 空间与布线复核

## kit01 原生运行

[kit01.json](kit01.json) 摘录 Minecraft 26.4.1、Fabric、`rsl-1.0-draft.3` 的两次独立运行，含运行号、候选号和判据结果。两次均完整执行。

| 工程 | 布局读数 | 原生观测 |
| --- | --- | --- |
| `demo.berth.Crossing` | 沿 +Y、+Z、+X 分别为 0、0、4 格 | 接收端 `arrival` 在 6gt 首次上升，PASS |
| [粉末跨区块](powder.rsl) 的 `kiln.crossing.Crossing` | 机械端口沿 +X 相距 4 格 | 品红色混凝土粉末从 (15,90,−6) 推到 (16,90,−6)，接收端 PASS |

粉末工程实际源文件名为 `src/berth.rsl`。在 `powder.channel` 中按 `world` 的次序读取每格状态。5 段连续记录覆盖 0–26gt 的 54 个 pre/post 相位。2–3gt 伸出，4–14gt 停留，15–16gt 收回，17gt 的活塞底座恢复未伸出。此次负载下方有支撑，未观测自由落下。任意时序的安全性仍为 UNKNOWN。

## 由观测复算

[analysis.json](analysis.json) 的 `offlineReevaluation` 由上述原始记录重新判读。`offlineEdits` 为三个分别修改内存副本的反例。删除第 2 段记录、将首段第 2 格标为未载入，均为 INCONCLUSIVE。将首段末格改为黑曜石，得到 STROKE_CLEARANCE 和 FAIL。阻挡格为 (16,90,−6)，可回查粉末工程第 6 行活塞、第 13 行粉末、第 21 行连接。

旧 [Delivery 记录](../../phase8-v12/logic/records.zip) 保留 draft.2 原判。对其边界读数独立分析只能识别伸出和停留，收回缺证。

### 初始净空之后的占用

`analysis.json` 的 `lateOccupancy` 对照修复前后两次离线判读。12 组均来自 kit01 同一通道的独立副本。区间、格位索引从 0 起算，格位沿 +X 排列。下表各位置的 Y=90、Z=−6。

| 对副本的改动 | 修复前 | 修复后 |
| --- | --- | --- |
| 保持初始姿态，从 post(1) 起 X=16 改为黑曜石 | 未见伸出 | post(1) 定位 X=16 |
| 从 pre(2) 起 X=16 改为黑曜石，到达上限设为 4gt | 6gt 超时 | pre(2) 定位 X=16 |
| 在 pre(2) 同时占用 X=13、16 | 缺到达证据 | 先定位 X=13 |
| 只把伸出段的 X=14 改为黑曜石 | PASS | pre(2) 定位 X=14 |
| 保留伸出，4gt 起末格为空，到达上限设为 4gt | 6gt 超时 | 仍为 6gt 超时 |

四次定位均报 `STROKE_CLEARANCE`，保留格内变化和活塞、负载、布线来源。伸出段活塞底座读数改为空气且末格占用时，影响 UNKNOWN，判据 INCONCLUSIVE。4gt 已证到达后从 15gt 起再占用末格，保留到达结果，新占用影响 UNKNOWN。首段换成移动中、停留或收回后的格位时，均缺少动作前读数。保留原记录、初始末格换成洞穴空气两个对照均通过。

## 静态复核

使用 `RslCompiler.check` 和 `compile`，对成功候选回读蓝图并从结构阶段逐段恢复至物理阶段，核对格位、端口及要求。[静态摘录](analysis.json) 的 `static` 提供读数。

- 以 [Guided](guided.rsl) 为第一组。第二组把可摆放范围的 X 下界改成 4，第三组只把 Ferry 内线和触点移到局部 X=2。去掉三个 require 后按 draft.2 重算，与[旧对照](../../design-v13/基线摘录.json)一致，接触格 X 为 3、4、5。加入约束按 draft.3 重算，得到 4、4、5。
- 只保留 X 下界、固定 boat 在 X=4，交换端口和反转轴分别得 −4。将 Ferry 的默认锚点设为 (2,0,0) 并沿 X 镜像，得 6。整机转向后局部轴 +X 映射为 −Z，仍为 4 格。固定在 X=3 无解。X=4 时在 (1,1,0) 加硬保留并自动连接，仍会报线路受阻。
- 取 X=5 的可移动端点，范围 5–7，禁止转向。新增 (5,0,0) 石块后，同一冻结要求重算得 6。把候选端口坐标改成 3 并保留旧通过状态，合并后此条 FAIL。将阈值改成 3 则冻结要求不匹配。
- [数组](../../phase8-v12/operators/array.rsl) 先循环约束再摆放，前三行沿 +Z 读到 0、2、4。[总线](../../phase8-v12/operators/wharf.rsl) 未选位时拒绝，跨分区也拒绝。用户声明的同名函数在两个修订中均可调用。[相对摆放及对接](../../phase8-v12/routing/examples/policies.rsl) 不产生额外连接，[固定线](../../phase8-v12/routing/examples/wires.rsl) 可编译。
- [相向活塞](../../phase8-v12/space/cases/motornone.rsl) 未授权时在 (1,0,0) 冲突，[显式共享](../../phase8-v12/space/cases/motor.rsl) 编译后互斥仍为 UNKNOWN，[条件为假](../../phase8-v12/space/cases/motorfalse.rsl) 报 SHARING_GUARD。[既有空间复核](../../phase8-v12/space/CheckSpace.java) 175 项无失败，覆盖 96 种姿态和 384 个往返变换格。
