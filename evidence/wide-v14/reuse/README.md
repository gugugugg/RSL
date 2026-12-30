# I2 并列程序字和 I3 共享支路

从仓库根目录执行。用 JDK 25、Python 和 `psutil`，把 `KIT` 换成解压的工具包，两个 `WORK` 目录分别使用新路径。各构建串行启动独立 JVM，每个 JVM 的堆上限为 256 MiB。

```powershell
python -B -X utf8 evidence/wide-v14/reuse/replay.py KIT WORK-A --timers
python -B -X utf8 evidence/wide-v14/reuse/replay.py KIT WORK-B --timers --cold-first
python -B -X utf8 evidence/wide-v14/reuse/replay.py KIT WORK-A --verify-only
```

用 `--cases program` 单跑并列实例，或在 `--cases` 后列出多个用例。去掉 `--timers` 可关闭方法计时。脚本沿用 [Measure.java](../../prototype-v14/incremental/Measure.java)，在工作目录中将物理生成计时点改到流式编译实际调用的 `lowerPhysical`，增加综合调用计数和候选回读时间。只调用离线编译接口。

| 用例 | 修改和检查 |
| --- | --- |
| `program` | [Twin.rsl](Twin.rsl) 的两个实例各自用两位地址读四个程序字。只把西侧实例地址 1 的指令从 1 改为 2。检查西侧逻辑和实物变化、东侧逻辑与格来源不变、东侧两条地址线复用。 |
| `move`、`swap` | 在 [channel.rsl](../../prototype-v14/incremental/channel.rsl) 上把共享驱动从 X = −1 移到 13 或 8。`swap` 同时移除一个接收端、增加另一个。核对扇出、受影响的下游时序和第三条隔离线路的搜索工作。 |
| `share` | 在 X = 32 的切片边界放置两个镜像的 [Tongue](../slices/Boundary.rsl)，移除原先登记在共享格上的第一方。检查石头仍在，唯一来源转给第二方，只移除一格独有的玻璃。 |
| `support` | 移除原型里的玻璃障碍。检查腾出的占用改变路径搜索，其他两支沿用父件。 |
| `profile` | 从交付档案切换到[历史档案](../../04/results/cascade/profile.json)，核对回退原因、零格复用和完整布线。 |
| `wrong` | 新工程入口换为 `Plateau`，交入 `Ridge` 的父件。检查显式拒绝、没有子候选、父件内容不变。 |

`summary.json` 分列父件、增量和冷构建。每个子目录保留请求、源文件、候选、工作量、进程峰值与原始计时。`physical-changes.json` 逐格列出变化。`--verify-only` 复读已有结果与四级中间表示，核对相同布局决策下的物理内容、来源、部署信息、时序和可执行测试。候选编号和缓存计量单独核对。

`readyMs` 从提交算到按索引重新打开蓝图，`apiMs` 到编译接口返回，`processMs` 包括新 JVM 启动和客户端复查。`stagesMs` 含嵌套调用，不能相加。`stageCalls` 记录实际调用次数，`prepare`、`alternatives` 和 `installCircuit` 分别对应逻辑准备、物理模板生成和安装。`routing.reusedExpansions` 只计省去的布线搜索展开。性能判读另按[配对与波动带要求](../../../RSL-v1.4-接口与验收.md#performance)处理。

## 接点和来源的复核

```powershell
python -B -X utf8 evidence/wide-v14/reuse/sections.py KIT WORK-C
python -B -X utf8 evidence/wide-v14/reuse/contacts.py KIT WORK-D
```

[sections.py](sections.py) 通过一个新的 MCP 会话在正、负坐标间写出 2,560 个方块。依次做基线、单点修改、单点冷构建、整份源码移行和移行冷构建。每次都用编号回读完整蓝图，比较结构、逻辑与物理中间表示中的格内容，检查布局条目数、唯一坐标和压缩包数据。另在保持大小、时间戳不变时修改档案标识，确认工具拒绝，并在还原后读取原标识。

- 单点换色时沿用 4 批、2,048 格的展开结果，重新展开 512 格。蓝图的 16 个空间节中有 15 个连同来源复用，完整 2,560 格写入仍经过检查。
- 全部行号加一，物理方块未变。此时重做 5 批，不沿用原来源节，2,560 个位置的来源行号均向后移一行。两份增量结果与各自的独立冷构建完全一致。[五次构建记录](../results/reuse/sections.json)

[contacts.py](contacts.py) 还需要原版引擎。依次安装改字前后的两个并列实例并驱动两个地址口，各自核对四个地址和公开输入坐标。[实际读数](../results/reuse/contacts.json) 和 [布局与搜索](../results/reuse/stable-input.json) 分开记录。
