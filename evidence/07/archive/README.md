# 工程迁移、结构交换与离线复验

**最终工具包复验**　修复后的 [twin-pass.rsproj](twin-pass.rsproj) 在 [Windows 新目录](release/comparison.json)和[无网络的 Linux 虚拟机](guest/README.md)分别重新导入、复编并实测。原候选的 50 个样本、16 条事件和 7 项断言逐项一致。下文保留较早的故障工程对照。

把 [twin.rsproj](results/twin.rsproj) 导入新的目录，指定一个空的外部库。包中带有源码、依赖、锁、版本档案、蓝图、冻结规范、原报告与原观测。导入时核对了候选号、规范号和三份运行输入文件的字节内容。[导入摘要](replay/import.json) 列出了实际选入、排除和缺失的资料。

## 运行结果

| 复测方式 | 样本与事件 | A、B 首次上升 | 结论 |
|---|---|---|---|
| [源码工程，Gradle 离线](replay/comparison.json) | 50 / 16，逐项相同 | 8gt、10gt | A 通过，B 超时 |
| [独立工具包，直接启动 GameTest](portable/comparison.json) | 50 / 16，逐项相同 | 8gt、10gt | A 通过，B 超时 |
| [独立工具包，CLI 解包与测试](cli/comparison.json) | 50 / 16，逐项相同 | 8gt、10gt | A 通过，B 超时 |

三次均由 `Judge` 对本次观测重新判定。前两次去掉本次运行号后，报告与包内原报告的字段差异为空。第三次使用较新的构建执行 `unpack` 和 `test`。除运行号外，仅 `environment` 有变化。新版本补充了通过核对的[场地观测](cli/site.json)，空的 `assumptions` 从数组变为对象。原测试刻意保留 B 路延迟过长的设计，复测应得到 `replayMatches=true` 和 `replayVerdict=FAIL`。[GameTest](portable/gametest.xml) 通过表示采集完整，机器的验收结论见[独立报告](portable/report.json)。

独立工具包只放三份启动脚本、RSL 模组和 `tools/lib`，使用含中文、空格的新路径。Java 25 通过本机缓存加载原版服务端，模组版本见[运行记录摘录](portable/runtime-excerpt.txt)。两种服务端都在同一台 Windows 机器上执行。还在隔离的 CPython 3.12.8 虚拟环境下，用标准库[独立恢复](replay/static-reader.json)了 16 格方块的顺序、坐标、状态、归属和源码来源。跨物理机器运行仍待验证。

## 复验原包

使用 PowerShell 7.2 以上和 JDK 25。从源码工程根目录运行。将 `$kit` 设为已解压的工具包绝对路径可核对独立启动，也可保持当前值走源码工程的离线 Gradle 入口。每次复测创建独立目录。

```powershell
$kit = (Get-Location).Path
$lib = if (Test-Path "$kit/tools/lib") { "$kit/tools/lib/*" } else { "$kit/rsl-tools/build/install/rsl/lib/*" }
$archive = (Resolve-Path evidence/07/archive).Path
$work = Join-Path (Get-Location).Path ".lab/replay-$([guid]::NewGuid().ToString('N'))"
java -cp $lib "$archive/OfflineReplay.java" prepare $work "$archive/results/twin.rsproj"
pwsh -File "$kit/scripts/Run-World.ps1" -Offline -Mode execute -Results "$work/runs" -Id replay -InputPath "$work/input"
java -cp $lib "$archive/OfflineReplay.java" judge $work "$work/runs/replay"
Get-Content "$work/runs/replay/comparison.json"
```

独立启动时，`pwsh -File "$kit/scripts/Prepare-Engine.ps1"` 可单独列出解析到的本机文件。缓存默认在 `~/.gradle/caches`，有其他位置时将 `GRADLE_USER_HOME` 指向其父目录。需要 Loom 缓存中的 Minecraft 26.4.1 服务端与已解包服务端、Gradle 缓存中的 Fabric Loader 0.20.1、Fabric API 0.170.0+26.4.1、GameTest API 4.0.56+d014d2f6ed 及清单列出的运行库。脚本不下载依赖，不随包分发游戏。每次运行使用结果目录下独立的 `.engine` 工作目录。启动日志和世界副本留在该目录，判定所需文件位于运行号子目录。

独立静态读回使用 Python 3.11 以上和归档时的[物理层](replay/physical.json)，不需要第三方包。

```powershell
python -m venv --without-pip "$work/reader"
& "$work/reader/Scripts/python.exe" -I "$archive/check_archive.py" "$archive/results/twin.rsproj" "$archive/replay/physical.json"
```

## 交换、依赖与候选

真实助手修订的[候选隔离与消费工程复验](candidate/README.md)包含保存、硬条件检索、显式提升、报告回读和消费工程编译的完整记录。

[归档时静态检查](results/archive-check.json) 包含每个样例的文件、格式版本、状态差异、库存检查数和损失清单。位置按原锚点还原，计入明确放置的空气。导出原版结构 NBT 与 Litematica 后逐格比较，四组样例两种格式的方块状态差异均为零。

| 工程 | 格数 | Litematica 区域数 | 核对内容 |
|---|---:|---:|---|
| 双延迟线 | 16 | 2 | 方块及朝向、延迟 |
| 加法器 | 98 | 16 | 稀疏布线 |
| 计数器 | 318 | 66 | 稀疏布线 |
| 分类器 | 36 | 8 | 滤斗及五槽库存 |

稀疏结构拆成多个连续区域，避免把间隙写成空气。外部结构文件无法携带 RSL 的逻辑端口、源码引用和完整设计信息。每个结果旁的 `.exchange.json` 记录损失、维度与锚点。另见[格式检查输出](format-verification.txt)，其中包含负坐标、跨维度、增量修改、实体、库存、原版结构及 Litemapy 负方向区域读回。独立读回使用 nbtlib 2.0.4 与 Litemapy 0.11.0b0，尚未在 Litematica 图形客户端中粘贴。

[ArchiveReview.java](ArchiveReview.java) 检查源码、锁、蓝图、规格和依赖版本。冲突时显示两条链，预览不改锁，显式别名同时选出石头和玻璃。候选默认检索命中数为 0，显式提升后为 1。

编译器调整依赖分析后，[复编结果](recompile.json) 中的设计号和规范号与历史值有变化。使用同一版编译器在打包前和解包后复编得到相同的设计号与规范号。另与历史包核对了格位、状态、分区、端口、实体、环境条件、测试动作和检查项，结果一致。复验历史包使用前面的 [OfflineReplay.java](OfflineReplay.java)，直接读取冻结的候选和规范。

在源码工程中，可将新生成结果写入独立目录。

```powershell
java -cp $lib "$archive/ArchiveReview.java" "$work/new-export"
```
