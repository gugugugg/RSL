# R101 与 R103　工程锁和模块作用域复核

首次从四个 Java 模块的源码隔离编译了 108 个文件，直接运行 `dev.rsl.tools.Main`。共 33 次离线 CLI 调用，7 次得到 `STATIC_OK`，9 次返回锁或工程包数据，17 次按预期拒绝输入。各次调用都符合脚本中的检查条件。使用 Temurin 25.0.2+10、Python 3.12.8 和 `examples/twin` 的目标档案。此记录覆盖第一阶段的工程解析、静态检查和离线重编。最终发行包与原生游戏行为由整合验收另查。

[复核脚本](./replay.py) 生成工程、依赖和输入变体。[33 份原始 JSON](./原始结果.zip) 逐份保留本轮 CLI 的标准输出。表中用文件名去掉 `.json` 后的部分定位。

| 核对项 | 实际结果 | 原始输出 |
|---|---|---|
| 显式锁与入口 | 有依赖但没有锁时指出清单行和依赖名。通过发布者和两个版本区分三个同名私有子件。依赖中的私有声明不能直接作为入口 | `missing-lock`、`create-lock`、`private-entry` |
| 同模块与导入 | 交换两个文件的内容，工程修订改变，设计编号与 6 格材料保持一致。末段名和别名都能访问公开声明。其他文件不能借用导入，裸成员和未导入的数学函数也被拒绝 | `materials`、`swapped`、`leak`、`wildcard`、`no-math` |
| 块内遮蔽 | 循环每轮声明 `start = start + i` 并复用放置名，生成两块石头和一块玻璃。越出条件块引用 `internal` 定位到 `src/peer.rsl` 第 8 行第 5 列 | `block`、`outside-block` |
| 类型与公开性 | 同一锁项的不同别名可以互传枚举和记录。跨版本枚举、跨发布者记录的错误同时给出两处声明。公开函数可使用私有范围别名，传 0 会失败。直接访问私有类型或子件、在公开签名泄露私有记录均被拒绝 | `different-version`、`different-publisher`、`private-type`、`private-member`、`limited`、`private-signature` |
| 离线升级 | 将 `studio/panels` 从 1 改为 2，预览同时列出 `metal/tile`，原锁字节未变。显式更新后铁块变为玻璃。版本冲突显示两条路径，加载器冲突指向第二层依赖 | `lock`、`preview`、`pinned`、`updated`、`upgraded`、`conflict`、`loader` |
| 选定入口与离线包 | 选择非默认入口 `app.Selected`，核对工程锁、蓝图内嵌锁与冻结规格内嵌锁相等。切到空库再导入，重编的入口、设计编号、规格编号和材料都与首次导出前相同 | `selected`、`pack`、`unpack`、`rebuilt` |
| 依赖缺失与修订冲突 | 只删去副本中的次级依赖文件 `src/spare.rsl`，导入列出该文件，工程检查拒绝缺失锁项内容。另一个副本只改锁内语义修订，导入列出冲突并保留原蓝图和规格 | `missing-source`、`damaged`、`mismatch`、`wrong-revision` |
| 历史重编 | [旧工程包](../../07/archive/twin-pass.rsproj) 的锁、蓝图和规格各缺一处语义修订。新编译产物标明 `rsl-1.0-draft.2`，同时报告缺项，解包所得原锁字节未变。该结果只证明可用现有源码重编 | `legacy`、`recompiled` |

首次选择和空库重编的 `designId` 均为 `design-7a814c0f-0b41-3a7d-80d6-1a909376bfcd`，`specId` 均为 `spec-47359f23-fdb5-33fb-b748-5d5865ffe550`。每次生成的候选独立编号。

## R103 与 K01　显式选择标准库入口

独立复查使用了三个锁定同一 `rsl/std@0.1.0` 的工程。原先，`lesson.bank` 中没有导入时，给 `design_compile` 传入 `entry = "std.timing.Lane"` 会报“未找到入口”。把同一个名字写到清单或给源码添加一条未使用的导入后即可编译。源码收集只考虑清单和导入，遗漏了调用者提供的限定名。

修复后，在隔离编译的 CLI 上通过 `serve` 重放三条 SDK 请求，仅调整输出目录。三次均为 `STATIC_OK`，设计编号都是 `design-591f6d30-9eaf-3ac9-a60d-df0cc5d4a885`，共 4 格石头、2 格红石线、2 格中继器。显式入口和清单入口的工程修订相同，额外导入改变源码后工程修订随之改变。

另用 `javac` 隔离编译 115 个 Java 文件，运行下方脚本复核原 33 项及新增 14 项。47 次调用均符合预期，其中 15 次返回 `STATIC_OK`，13 次返回工程、锁或归档信息，19 次拒绝输入。新增项目如下。

| 核对项 | 实际结果 | 原始输出 |
|---|---|---|
| 按需加载 | 默认检查的源码清单不含 `timing.rsl`。显式入口、静态检查、清单入口和先导入再编译的设计编号一致。仅选择入口没有改变工程修订 | `entry-lock`、`entry-inspect`、`entry-explicit`、`entry-check`、`entry-manifest`、`entry-import` |
| 导入作用域与传递引用 | 显式选取入口后，未导入的本地 `timing.Lane()` 仍报 `UNKNOWN_OR_PRIVATE`。直接选 `std.sorting.SlimeSorter` 能加载其依赖，生成 36 格 | `entry-not-import`、`entry-transitive` |
| 测试台与冻结规格 | 在隔离工程的私有库构造 `rsl/std@probe`，公开测试台 `std.checks.Probe` 能选取另一模块的 `std.parts.Target`，私有测试台报 `PRIVATE_ENTRY`。按冻结规格重编的入口、设计编号、规格编号和工程修订都不变，工程包导出成功 | `test-lock`、`test-explicit`、`test-check`、`test-private`、`test-frozen`、`test-export` |

[显式入口复核原始记录](./显式入口复核.zip) 中，`cli/` 保存 47 份标准输出，`sdk/` 保存原始审查通信、重放请求与回复，以及三个工程的清单、锁与源码。重放时各工程的 `profiles/lab-fabric.json` 使用仓库的 `examples/twin/profiles/lab-fabric.json`，将请求的 `project` 和 `out` 路径换为本地工程及新目录，按行传给 `serve`。

本轮的 `selected` 和 `rebuilt` 仍是同一设计，规格编号均为 `spec-d320428a-2821-3dbf-9e0c-d42cc9eb3c8c`。与首次记录比较，`scenario.json` 的 `dependencies.profileId` 已更新，冻结规格新增环境和测试参数声明以及环境和目标的类型实参字段。两轮的原始记录分别保存。

## 复核方法

在仓库根目录运行以下 PowerShell 命令。脚本使用本地 JDK，不改系统设置。依赖库为 `dist/RSL-0.1.0/tools/lib` 下的 Gson 和 Error Prone 注解包。

```powershell
python -X utf8 evidence/phase1-v12/packages/replay.py --jdk 'C:\Program Files\Eclipse Adoptium\jdk-25.0.2.10-hotspot'
```

脚本在 `.lab/phase1-v12/packages/replay-*` 新建目录，保存隔离类文件、工程、候选、归档和各次输出。所有检查通过后输出 `PASS` 与本次路径。负例要求 CLI 确实返回错误并包含相应诊断。脚本不触发游戏服、部署或发布。若要直接复核指定构建，可以追加 `--classpath` 传入该构建的 CLI 类路径及依赖。
