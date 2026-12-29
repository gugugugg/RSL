# RSL v1.2 第一阶段复核材料

[阶段报告](../../RSL-v1.2-第一阶段开发与复核.md) · [离线波形与条款](复核浏览.html) · [工具包](../../dist/RSL-0.1.0-v1.2-stage1.zip) · [源码快照](源码快照.zip) · [原始记录](复核材料.zip) · [六路延时阵列](六路延时阵列.zip)

## 查找一条结论

| 想了解的问题 | 入口 |
| --- | --- |
| 写在测试头里的参数有没有到达机器 | [实测对照 G01](实测复现.md#G01)、[参数与六路阵列](../../docs/stage1.md)、[全六路独立测量](array/README.md) |
| 哪个阶段要做什么，哪些义务还未兑现 | [任务、选择和验收场景](范围与验收.md)、[条款对照](条款对照.md)、[机器索引](追踪索引.json) |
| 新语法在哪一步生效，哪些仍会被后端拒绝 | [语言复核](语言复核.md)、[解析与定位](syntax/README.md)、[静态语义](semantics/README.md) |
| 名称、依赖、常量和参数如何解释 | [工程与包](packages/README.md)、[求值与默认实参](eval/README.md)、[冻结值](frozen-values/README.md)、[参数重绑](binding/frozen.json) |
| 数值、强度与位宽如何验证 | [数字和量纲](numbers/README.md)、[越界与显式转换](numbers/dynamic/src/layout.rsl)、[逻辑门网](logic/README.md)、[原生信号](signals/board/src/layout.rsl) |
| 复制、封装与实际格位归属是否可靠 | [实例与集合](instances/README.md)、[五种写入的来源和归属](binding/normalized.json) |
| 档案差异、时间边界和探针会不会影响结果 | [目标档案](profile/README.md)、[时间与强度校准](calibration/复现.md)、[重复测量](calibration/final/comparison.json) |
| 旧工程是否仍能查，原版运行到哪一步 | [旧记录读取](交付/历史记录.json)、[空库恢复](交付/独立复测.json)、[原版独立交互](vanilla/summary.json) |
| 这是哪个版本，能否独立重建 | [核对结果](交付/交付核对.json)、[变更范围](交付/变更清单.json)、[重建](交付/重建.json)、[发行检查](交付/发行检查.json) |

[实测索引](实测索引.json)按 `runId` 标识原生运行，`runs[].folder` 指向[复核材料](复核材料.zip)内部的目录。每条记录保留候选、规格、原始采样、报告、执行信息、场地与 GameTest 结果。所有重复的目标档案逐份核对后合并在 `profile/profile.json`。原始调用保留采集时的本机文件名，转移到其他目录时使用压缩包内相对路径。该包不含 Minecraft 程序和游戏存档。

浏览页将测量与条款数据直接嵌在 HTML 中，打开即可查看。页面内的原始记录下载和源码链接使用相对位置，需要保留目录结构。只想体验机器可解压工具包，再将六路阵列包解压到同一目录。运行[阵列说明](array/README.md)中的命令。

## 先离线复算

在源码工作区根目录使用 PowerShell 7.2 以上版本、JDK 25 与 Python 3.12。以下命令每次写入新目录。第一组只依赖已解压的工具包、当前目录的索引、[回放脚本](replay.py)和[复核材料](复核材料.zip)。

```powershell
$kit = (Resolve-Path 'dist/RSL-0.1.0-v1.2-stage1').Path
$proof = (Resolve-Path 'evidence/phase1-v12').Path
$work = (New-Item -Type Directory -Path ".lab/review-$([guid]::NewGuid().ToString('N'))").FullName
python -B "$proof/replay.py" $kit "$work/replay"
```

预期 56 份报告全部与观测重算结果一致，另外三份改成 PASS 的副本均被拒绝。参见[原始结果](交付/回放.json)。退出码为 0 的纯测量没有总体判定，FAIL、ERROR、INCONCLUSIVE 分别为 1、2、3。成功复算一份失败报告表示读到了相同反例。

以下复核可独立执行。历史读取需要源码工作区原有的 `evidence/02/release`。校准对照由另外的服务端批次产生，未重复计入上述 56 个编号。

```powershell
python -B scripts/verify_release.py $kit "$work/distribution"
pwsh -NoProfile -File "$kit/scripts/Test-Portable.ps1" -Destination "$work/restore" -ReplayOnly
python -B "$proof/verify_binding.py" $kit "$work/bindings"
python -B "$proof/verify_previous.py" $kit "$work/history"
python -B scripts/verify_calibration.py "$proof/calibration/final"
python -B "$proof/calibration/controls/verify_controls.py" "$proof/calibration/final/controls" "$proof/calibration/final/profile/profile.json" "$proof/calibration/final/controls/no-support"
```

[发行检查](交付/发行检查.json)对两份预览同时核对 CLI、Java、Python SDK 和独立 MCP 的设计、来源与轨迹查询，并通过 CLI 和 Java 复判。检查了 33 个 MCP 工具的清单和重名情况。没有逐个调用所有工具。

## 用新世界测量

先根据[引擎准备](../../docs/engine.md)设置本机环境。沿用上面的变量。在完整源码工作区执行，脚本读取指定包的工具、模组和示例。为了与基线使用同一输入，[旧反例复跑](revisit.py)还读取 [G01 至 G18 旧档](../gap-v12/复核材料.zip)。删除各脚本的 `--native` 参数可仅检查静态部分。

```powershell
python -B "$proof/revisit.py" $kit "$work/cases" --native
python -B "$proof/verify_projects.py" $kit "$work/projects" --native
python -B "$proof/verify_signals.py" $kit "$work/signals" --native
python -B "$proof/verify_edge.py" $kit "$work/edge" --native
python -B "$proof/verify_range.py" $kit "$work/numeric" --native
python -B "$proof/verify_array.py" $kit "$work/array" --native
python -B scripts/verify_twin.py $kit "$work/twin"
pwsh -NoProfile -File "$kit/scripts/Test-Portable.ps1" -Destination "$work/native"
```

上面八组共 54 次实际运行。其余两次按[教程最后一节](../../docs/stage1.md)从同一份六路候选发起。重新开始会分配新候选号与运行号。复核时比对选中的设计、规格、方块状态、触点时刻与诊断。每次原版独立检查另按[原版说明](../../docs/vanilla.md)进行。

## 源码与构建

[源码快照](源码快照.zip)收录五个模块、Gradle Wrapper、依赖清单、示例、库、文档、构建脚本和重建当前预览所需的材料。完整的历史档案、复核索引和本地游戏缓存留在原工作区。独立复验使用本机已缓存的开发依赖，Gradle 构建与脚本测试分别记录。

```powershell
Expand-Archive -LiteralPath "$proof/源码快照.zip" -DestinationPath "$work/source"
Push-Location "$work/source"
try {
    .\gradlew.bat --offline build :rsl-tools:installDist
    pwsh -NoProfile -File scripts/New-Distribution.ps1 -Destination dist/RSL -Archive
    python -B scripts/verify_release.py dist/RSL .lab/verified
} finally {
    Pop-Location
}
```

[变更清单](交付/变更清单.json)用开发开始时保留的 274 份文件作逐字节对照，列明同范围新文件和内容变化。入口文档、设计稿与重建辅助文件作为额外材料单列。
