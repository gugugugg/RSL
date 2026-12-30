# v1.3 发行包实测

[ZIP 工具包](../../../dist/RSL-0.1.0-v1.3.zip)的构建号是 `v1.3`，工具和 Fabric 模组的包版本是 `0.1.0`，语言版本为 `1.0`。在 Windows 11、Java 25.0.2、Minecraft Java 26.4.1 上完成。所有新运行在独立的服务端工作目录内进行。

## 清点与接入

- [文件清单核对](manifest-check.json)记录了 ZIP 大小 8,241,574 字节。原发行目录、ZIP 和新解压目录的 141 个文件逐字节相同，合计 53,797,143 字节。清单列出其中的 140 个有效载荷，另一个文件是清单本身。发行包内 119 处本地文档链接均能定位。模组内有核心库，未打包原版游戏类和游戏资产。
- [接口核对](interfaces.json)记录了 15 个示例的编译及蓝图回读、54 个 MCP 工具的发现、通过和失败两份预览。命令行、Java、Python 客户端和 MCP 的查询、源码定位、波形与分页结果相同。解压后的工具目录保持不变。工具数按接口清单计，实际操作覆盖见以下运行记录。
- [重新导入与执行](fresh.json)在外部库为空时重开 `examples/twin-pass.rsproj`。原判通过，重编的物理改动数为零。另起原生世界取得新运行号，50 条采样、16 条事件和两个上升沿与原记录一致。
- 实际执行[上手指南](../../../docs/v13.md)里的 PowerShell、Python 片段和[隔水传信示例](../../../examples/berth/README.md)。前者核对预览、一个新原生反例和迁移副本，原项目保持旧锁。后者的端口沿局部轴相距 4 格，信号在第 6 刻到达。[实测运行号](replicated.json)可区分两台机器。

## 从 MCP 连接到改机复验

在含中文和空格的新目录复制工具包，按[外部客户端教程](../../../docs/mcp.md)直接启动 Java，按初始化结果发送通知并读取工具清单。实际响应编号顺序为 1、2、4、3，按请求编号即可还原对应关系。随后在同一个 Python 会话中逐段执行该教程的 7 个代码块。

[运行记录](mcp-guide.json)包含 5 个独立运行号。原机和自动修复时的故障复现均为 `FAIL`，B 路在第 10 刻到达。自动修复后的首次复验、单独重跑和直接指定参数的改机均为 `PASS`，两路在第 8 刻到达。五次的 `specId` 一致。预览和差异检查仅改变局部 (2,1,2) 的中继器，把延时从 3 改为 2。原始 `src/twin.rsl` 字节不变。

## 独立启动与恢复

[六种启动配置](fresh.json)每种都新开一个 24 刻的世界，取回同一条 `TIMING_LATE`。要求第 8 刻，实际第 10 刻，求值在第 12 刻。每种均用本次原件再判一次。

| 启动方式 | 启动游戏的方式 | 工具主动应用 JVM 调优 |
| --- | --- | --- |
| `rsl.bat` 和本机导出引擎 | Java | 是 |
| 直接运行 Java MCP 主类 | Java | 是，仅游戏进程 |
| Windows 发行包从本机 Gradle 缓存准备引擎 | Java | 是 |
| `RSL_DIRECT_ENGINE=0` | PowerShell | 原脚本 |
| 调用方设置 `JAVA_TOOL_OPTIONS=-XX:+UseG1GC` | Java | 否 |
| `RSL_ENGINE_TIER1=0` | Java | 否 |

- 通过[任务复核](../../../scripts/verify_jobs.py)执行查库、静态筛选、取消、单次、批次和分支。对照成员通过，改变输入的成员与分支按预期返回 `TEST_INPUT`，分支前缀中 33 条采样和 10 条事件相符。
- 再按[同根任务脚本](../session/reproduce.py)实跑。六次提交封存 8 份报告，共用 192 刻。批次执行中取得的旧页只含编号 0 和 1，刷新后才出现编号 2。取消发生在最终批次，已完成的两个成员可查，剩余一项未派发。终止后不能继续提交。
- [局部页实测](fresh.json)中双路短版 24 刻、长版 4,120 刻。完整波形分别为 20,094 和 2,006,468 字节，读取相同五条证据分别为 4,423 和 4,429 字节。两次重复取页各读 475 字节索引，未读观测原件，完整解码次数为零。这里是最终解压包的功能核对，独占测量见[读取开销](../reading/README.md)。

## 从设计判例回到原件

- 使用最终解压包的库运行[逐档复判程序](../diagnosis/replay/Batch.java.txt)，核对三个路径清单。[233 个条目](archive.json)按原清单顺序保存，对应 213 个独立运行、5,786 条检查。打开与关闭解释的完整判定相等，原报告中的诊断、检查、指标、状态、未执行、未覆盖、纯测量与完成标记均一致。
- [最终副本复验](replicated.json)以新的运行号实跑分拣、长锁、短脉冲、卸载和演员 5 例。持续锁定时空桶未到箱，三刻脉冲使空桶到箱。两者期末同为 11 件。分拣例 6 次取货全部有回执，期末 688 件。卸载例的 2 个缺口仍在。
- 再执行[物流](../flow/README.md)、[摘要](../jobs/README.md)、[检查覆盖](../compat/coverage/README.md)与[时序边界](../reading/README.md)程序，所得结构化结果分别与原摘录相同。物流中的旧版对照共 115 次运行、200 组判据。165 组通过，17 组失败，18 组证据不足。
- [农场复核](farms.json)把隔离副本的临时目录名统一后，与上轮对应的 34 份统计结果相同。再用最终包复判双人、入区和整桶收集三场，新旧结构化结果一致。双人场仍由场地承担 `NO_SINGLE_OBSERVER`，入区读到 50 个独立主体，整桶场读到 62 件首达、68 件末存。首包试验缺少的盘点或主体承诺仍保留为缺证或复判不一致，见[判读依据](../farm/README.md)。
- 重新导入[三路发货机两份工程](../joint/README.md)，同一冻结规格下先失败后通过。入口、授权、归档和预算的完整过程见该节。复跑不借用原任务账本。

## 复查入口

仓库根目录下，以下命令将输出写入事先未使用的目录。在 Windows 上使用 PowerShell 7、Java 25 和 Python。前两项可直接复判。启动原生世界前按[引擎说明](../../../docs/engine.md)准备依赖。发行包已解压到 `$kit`。

```powershell
$kit = (Resolve-Path dist/RSL-0.1.0-v1.3).Path
$work = (New-Item -ItemType Directory F:/RSL/release-review).FullName
python -B scripts/verify_release.py $kit "$work/interfaces"
& "$kit/scripts/Test-Portable.ps1" -Destination "$work/replay" -ReplayOnly
& "$kit/scripts/Test-Portable.ps1" -Destination "$work/world"
python -B scripts/verify_jobs.py --kit $kit "$work/jobs"
python -B evidence/v1.3/joint/reopen.py $kit "$work/joint"
python -B evidence/v1.3/reading/measure.py $kit "$work/reading"
python -B evidence/v1.3/session/reproduce.py $kit "$work/session"
python -B evidence/v1.3/native/reproduce.py $kit "$work/native"
```
