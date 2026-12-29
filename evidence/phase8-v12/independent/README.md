# R811 语言与 MCP 独立工程复核

两项复核从独立编写的源码开始。将预期写在试验计划里，再从公开入口编译、运行和复判。两套工程只取用交付包提供的 Minecraft 版本档案。

| 工程 | 核查目标 | 运行前确定的依据 |
|---|---|---|
| [双泊位会合铃](quay/src/quay.rsl)和[硬件模块](quay/src/relay.rsl) | 数组与跨模块复用、实际驱动时刻、冻结判据、单点修复、历史恢复与工程移交 | [两条线路和售票箱](plan.md) |
| [盐场出货印](supplement/seal/src/gantry.rsl)和[附加诊断](supplement/inspect.rsl) | 从故障时窗回溯参数，经 MCP 预览并修复，核对原组两份同条件样本及附加诊断的归属 | [原组、探针和延迟送料](supplement/plan.md) |

## 正式交付包复判

本页和盐场的原生运行采自 `terminal-mcp`。它与最终交付的 `terminal-rsl` 有[四个文件不同](../operators/records/release/package-comparison.json)。用最终 ZIP 的独立副本启动 MCP，逐份复判[双泊位 5 份原始记录](final/quay-observations.zip)和[盐场 14 份原始记录](supplement/mcp/records.zip)。[19 份结果](final/verification.json)中的运行号、候选、规格、判定、逐项检查与信号沿都与原件一致。包括预设故障与反例在内，12 份通过、7 份失败。

这一步只读既有观测，不创建新世界。把当前目录切到仓库根目录即可复验。

```powershell
$work = Join-Path '.lab' ('rejudge-' + [guid]::NewGuid().ToString('N'))
python -X utf8 -B evidence/phase8-v12/independent/rejudge.py dist/RSL-0.1.0-v1.2-stage8 $work
```

## 从前一联测包首次接入

[首次使用记录](mcp/first-use.json)来自单独解压到中文带空格路径的联测包。将 ZIP 中全部 135 个文件与验收用目录逐一比对，内容一致。按包内 `docs/mcp.md` 的配置，分别从 `rsl.bat mcp` 和 Java 主类通过标准输入输出连接。两种方式均协商到 `2025-11-25`，列出 54 个工具，搜索 `Lane` 得到相同的两条结果。

用 MCP 编译随包示例，再读取包内两份历史记录。故障记录的第二路应在 8gt 上升，实测为 10gt，断言在 12gt 判定。授权范围仅含 `b.tail` 时，修复预览只把机器坐标 `(2,1,2)` 的中继器延迟从 3 调到 2，尚未应用。该检查没有启动新世界。下列两个独立工程使用各自的源码和工作目录。

## 双泊位实测

[实测记录](mcp/results.json)中的原规格为 `spec-21809072`，下文仅写标识符前缀。两路呼叫分别在 0gt 和 4gt 发出，均要求 14gt 响铃。只改测试函数的副本编译出了新规格 `spec-434e086c`，实物保持不变。按旧运行号重测仍执行旧规格。

| 操作和波形 | 运行号 | 拖船铃 | 渡船铃 | 原规格判定 |
|---|---|---:|---:|---|
| [原故障](mcp/original-waveform.json) | `run-7644e383` | 14gt | 16gt | 第二路迟 2gt |
| [把测试函数改到 16gt，按故障运行号重测](mcp/retake-waveform.json) | `run-797a749f` | 14gt | 16gt | 第二路迟 2gt |
| [只把第二路末级从 4rt 调到 3rt](mcp/corrected-waveform.json) | `run-fc6bc566` | 14gt | 14gt | 通过 |
| [从修复运行的 pre(8) 恢复](mcp/restore-waveform.json) | `run-05b4f109` | 14gt | 14gt | 通过，L3 一致 |

CLI、Python SDK 和 MCP 都将迟到信号追至世界坐标 `(-15,85,31)` 和 [quay.rsl 第 6 行](quay/src/quay.rsl#L6) 的 `ferry.trim`。改动磁盘上的材料、落点和预装数量后，旧候选的蓝图和安装输入未变。无效档位、访问未公开声明、数组长度不匹配、过期修订和越权编辑均得到对应错误。

在 pre(0) 历史边界，售票箱第 4 槽有 9 张纸。该边界与 `item.initial` 事件的序号均为 3、时刻均为 0gt。事件的 `phase=tick` 表示所属推进片段，`samplePhase=pre` 对应历史采样点。

[盐场的实测与原始记录](supplement/README.md)另行展示 MCP 修复、辅助探针和额外用例。分别扣下一项原验收时，重复引用、旧候选通过项、诊断和快照恢复均未补齐缺项。交回三项原验收后才通过。

## 离线移交与回读

在同一台机器的另一份 ZIP 解压目录，使用空元件库和独立状态目录，导入[故障工程](mcp/quay.rsproj)和[修复工程](mcp/quay-fixed.rsproj)。[收件人回读记录](mcp/recipient-cli.json)显示三份报告均与存档内原始 JSON 一致，故障报告保留 `FAIL` 并返回退出码 1，修复父子记录均为 `PASS`。按运行号查回的规格与修订一致。

另在带引擎的导入目录，使用随工程移交的 pre(8) 快照执行原生恢复 `run-8e0d4f18`。恢复等级 L3，双路均在 14gt 上升，全程与 `run-fc6bc566` 一致，沿用原规格修订 `rev-b92b02cd`。双泊位共执行 5 次原生运行，每次推进 39gt。两次恢复用于核对历史和移交，均未增加独立样本。

只需查看修复记录时，在解压的工具包根目录执行下列 PowerShell 命令。将首行换成存放两个工程包的实际目录。父子关系按报告中的 `branch` 识别，索引顺序可能不同。

```powershell
$evidence = 'F:\Projects\ChatGPT\红石语言\evidence\phase8-v12\independent\mcp'
$project = Join-Path $PWD ('out/收件人回放-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
$pkg = .\rsl.bat unpack "$evidence/quay-fixed.rsproj" --out $project --json | ConvertFrom-Json
$bp = Join-Path $project $pkg.blueprint
$spec = Join-Path $project $pkg.spec
foreach ($id in $pkg.indexedRuns) {
    $run = Join-Path $project "out/runs/$id"
    $v = .\rsl.bat test --blueprint $bp --spec $spec --report "$run/report.json" --json | ConvertFrom-Json
    $v | Select-Object runId, status, observedEdges
    if ($v.branch) { $child = $id } else { $parent = $id }
    .\rsl.bat history show "$run/history.rsev" --at 0gt --phase pre --json
}
.\rsl.bat history compare $parent $child --project $project --json
```

## 复跑双泊位

从仓库根目录用 PowerShell 7、JDK 25 和 Python 3.10 以上版本运行。先保证本机的离线服务端已准备好。将第一行改为要检查的解压目录。

```powershell
$kit = 'dist/RSL-0.1.0-v1.2-stage8'
$env:JAVA_HOME = 'C:\Program Files\Eclipse Adoptium\jdk-25.0.2.10-hotspot'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
$env:RSL_ENGINE_HOME = Join-Path (Get-Location) '.lab/engine-portable-test/备用引擎'
$script = 'evidence/phase8-v12/independent/verify.py'
$label = 'recheck-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
python -B $script $kit --label $label --static-only
python -B $script $kit --label $label
```

直接运行最后一行也会先完成静态检查。若只复查恢复修订，可加 `--recovery-only`，仅实测修复候选并按该轮快照恢复。每轮新复核使用新的目录名。运行器在 `.lab/phase8-v12/independent/<label>/` 保存包副本、工程副本、命令、原始回答及试验目录。机器文件与测试源码都从本目录的 `quay` 复制，版本档案单独取自发行包 `examples/bank/profiles/lab-fabric.json`。无标准库依赖。复验之前逐文件比对交付包清单中的内容。

静态检查按 CLI 的 `check`、`compile` 和 `installation` 取得候选及安装输入。Python SDK 和独立 MCP 进程对照蓝图、世界坐标、预装、越权编辑及编译错误。新改动只在工作副本中生效。导出后再在新目录导入，核对原候选、编译修订、规格与逐格实物差异。

共享开发机上，原生试验通过 `.lab/phase8-v12/lane.py` 排队，由 `native.py` 在同一时段串行调用交付包 `rsl.bat`。记录原故障、改辅助函数后按原运行号重测、单点修复后按原规格号重测和第 8gt 的恢复结果。判读时分别检查断言和实际信号边界。原故障与改函数试验预期为 `FAIL`，CLI 退出码为 1。执行错误与不符合预期的结果会中断验收。

完整核查再把修复候选及原规格导出为 `quay-fixed.rsproj`，在 `runs` 中选择父子运行，在 `extras` 明确列入 `history/0/pre-8.rssp`。新目录导入后逐一复判，用 `history_compare` 核对父子关系和事件。再从新目录的快照启动一次原生恢复。只选子运行会同时带上父运行。没有选择快照时，应仍可读记录，查询结果应同时说明快照曾被保存、当前文件缺失及其原因。
