# R109 与 R110　实例、权限与集合生成

本轮用 Temurin 25.0.2+10 从源码隔离编译 `rsl-core` 和 `rsl-compiler`，调用公开接口 `RslCompiler.compile` 和 `compileTest`。共 181 次调用，84 次生成蓝图，97 次给出预期诊断。首组 91 例有 53 次生成、38 次拒绝，详见 [逐例结果](./results.tsv) 和 [原始字段](./selection.json)。另有 90 例针对独立审查的发现复核，结果列于下节。`OK` 只表示离线生成成功。世界实测由整合验收记录。

| 核对项 | 复核结果 | 可查案例 |
|---|---|---|
| G11 逐项构造 | 两组各有 48 格、6 个独立实例、12 个中继器。统一阵列的两级都是 1rt。按下标生成的阵列只有 `lanes[3]` 末级是 3rt | `uniform`、`newrows` |
| G12 一次放置 | 重放诊断同时指向构造、首放和重放。循环重用同一句柄列出 `list[0]`、`list[1]`。未放置项定位到第 15 行第 16 列的构造 | `dup`、`twice`、`unbound` |
| 普通值与句柄 | 拷贝后新旧数组元素分别为 9 和 1，玻璃生成于 (1,0,9)。同一记录内的句柄在复制后仍能修改同一实例。传定义成功，定义和实例互换均被拒绝 | `copy`、`copyMulti`、`handleCopy`、`handleRecord`、`definition`、`wrongDefinition`、`wrongInstance` |
| 访问权与初始化 | 放置前的库存初始化保留第 49 行来源，最终归属 `s.hidden`，位置 (12,0,0)。未公开时旧句柄、旧区域、父坐标均不能改写。显式公开后两种引用均可写，只读公开时均不可写 | `prior`、`staleAlias`、`staleRegion`、`staleSelf`、`publicHandle`、`publicOld`、`publicReadonly`、`publicReadonlyOld` |
| G14 公开范围 | 不能从父坐标重新声明私有接触格或转出私有区域。合法转出的两格可修改，扩展到第三格被拒绝 | `private`、`exposed`、`readPublicRegion`、`escapePublicRegion`、`illegalPublicRegion` |
| 端口与句柄类型 | 经包装转出的不同位宽仍不可混合，延时不同且公开类型相同可混合。反向切片从原第 3、2 位映到第 0、1 位，单独转出第 1 位保留原位号 | `wrapperWidth`、`wrapperDelays`、`exposedSlice` |
| 体参数与实际接触面 | `Component<Header>` 的契约缺省为 2，实际定义缺省为 3。通过契约构造时生成于 x=2，无该形参的转出规格下按实现缺省生成于 x=3。反向、错位和交换两位的触点均被拒绝 | `KnownFace`、`Forwarded`、`SwappedFace`、`ShiftedFace`、`Reordered` |
| 展开路径 | 直接重入和经体参数重入都报告完整构造栈。跳过的构造分支不触发重入或除零。内层修改外部变量后同名遮蔽保留原修改 | `Reenter`、`ThroughArgument`、`Skipped`、`skipConstruction`、`shadowMutable` |
| 集合顺序 | 逆序放置路径依次为 2、1、0。映射按插入顺序 3、1、2 放置。映射和集合删除 3 再重插后按 1、2、3 遍历，循环内逐个删除未改变本轮序列 | `reversed`、`mapHandles`、`mapOrder`、`setOrder` |
| P04 整机经元件转出 | 3 路、5 路各仅将 `rows[1].dst`、`rows[2].dst` 接至 `receiver.src`。方块、来源和外层输入端口归属 `box.core.rows[1]`、`box.core.rows[2]`，出口均属 `box.core.receiver`。蓝图各含 32、48 格石头、红石线和中继器，两次驱动保留在场景中 | `Three`、`Five` |
| G01 目标绑定 | 只给测试头、外部重复同值、经计算或条件转传都得到 8gt 形参和末级 `delay=4`。条件未取分支未进入来源链。外部冲突和缺少形参定位到第 25 行第 33、23 列 | `testHead`、`repeatHead`、`computedHead`、`branchHead`、`wrongHead`、`missingHead` |
| P12 依赖来源 | 使用两层内存锁与包源码。非法状态指出 `bob/parts@2.0/module2.Unit`、`rack.unit` 及文件第 3 行第 16 列。手搭沙子的支撑条件在 (12,0,0) 列为待核实 | `badProperty`、`unknownSupport` |
| 固定放置的约束 | 生成期布尔条件按声明处的值检查。G02 两个世界时序上限各自保留 3gt、9gt、端口、边沿和原行列，进入 `pendingChecks`，本轮未做该硬上限的世界判定 | `requireCapture`、`requireFalse`、`limit`、`slack` |

`example-` 开头的六项直接编译既有工程的机器入口。twin、cascade、space、relay、validation、crossbar 分别得到 16、16、273、88、8、1367 格，relay 保留两个分区。G16 的多分区映射仍按后续阶段功能报告，库存已附着时整体替换指出两处来源，未执行重新装载。`sameOnly` 不授权跨实例合并。

## 独立审查回查

按总体设计第 159、238、240、341、457 行和核心文法的实例规则，复跑独立审查的 82 例，并补核 8 个直接相关的组合。90 例中有 31 次生成、59 次拒绝。原 82 例中，7 例的通过或拒绝结果发生改变，另有下标、来源和诊断修复。[输入](./review.txt) 前 17 行是共用声明，之后按 `## 文件名` 划分各例。合并共用声明后可逐字节还原 90 份送编源码。另见 [逐例结果](./review.tsv) 和 [实例、放置及来源字段](./review.json)。

| 核对项 | 复核结果 |
|---|---|
| 原下标 | `viaSlice` 和 `viaSliceCopy` 的结构与方块来源按 `rows[3]` 到 `rows[0]` 排列。`viaAlias` 与 `viaSliceAlias` 都将 `slot[3]` 映回 `rows[3]`，后续三项同理。`viaRecord` 只保留一次下标和成员名 |
| 构造与放置 | `viaDuplicate` 指出先放 `rows[3]`，再尝试放 `rows[2]`。`viaSliceRepeatAlias` 同时显示两次的别名和原数组下标。`missingRow` 定位到 `rows[2]` 的构造 |
| 公开类型 | `iface_literal_mixed`、`iface_localassign_mixed` 的 2 位和 4 位无法混用。`iface_single_mixed` 两边各取一位，均为 `Signal<Bit>`，可混用。经条件分支修改局部变量时，`dynamicDiff` 按实际转出的两种位宽拒绝，`dynamicEqual` 两组都是 2 位，允许生成 |
| 只读区域 | `area_Cloak_old`、`area_Cloak_oldBefore`、`area_Cloak_asAlias` 换层后都保留只读限制。对应 `area_Locker` 可写路径允许装入 1 件石头。显式只读区域仍不可写 |
| 公开范围 | `area_grow` 不能将扩大后的区域转出。`areaUnion` 合并同一所有者公开的两格后可以转出和改写，其余两格仍是石头。`areaUnionWider` 扩大后被拒绝 |

## 复核

在工程根目录运行下列命令。可在 JDK 路径之后另给目标档案路径。脚本在 `.lab/phase1-v12/instances/` 创建独立目录，逐例比对输出与归档，列出有差异的案例名。

```powershell
python evidence/phase1-v12/instances/replay.py 'C:\Program Files\Eclipse Adoptium\jdk-25.0.2.10-hotspot'
```

[脚本](./replay.py) 只从 [旧复核包](../../gap-v12/复核材料.zip) 读取 16 份源码。[Replay.java](./Replay.java) 同时读取既有样例、[共用声明](./common.rsl)、[机器体片段](./cases.txt)、[契约与重入复核工程](./contracts.rsl) 和 [审查复核输入](./review.txt)。本轮复跑时 twin 示例档案与 [正式校准档案](../calibration/profile/profile.json) 均为 `rsl-8575b9a3-66c4-3a99-893e-72ce1c72da02`。
