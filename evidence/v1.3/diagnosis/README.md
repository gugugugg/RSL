# v1.3 判定解释的旧档对照

这批离线复判覆盖 **233 个归档路径、213 个不同的 `runId`、5,786 条报告检查**。在每个路径上，关闭和开启解释收集得到的判定报告都相等。另与原归档逐项对照的八个字段也全部一致。原档中的失败、错误和无法判定均予保留。

## 样本范围

按路径计数。清单第 n 行对应同组 JSONL 第 n 行。按运行号去重时，工坊主组与补充组有交集。

| 样本 | 路径 | 不同运行号 | 检查 | 问题 | 指标 | 两次判定相等 | 归档八项相等 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 阶段 8 [清单](archive-paths.txt) · [逐档结果](archive.jsonl) | 157 | 156 | 596 | 54 | 54 | 157 | 157 |
| 工坊主组 [清单](workshop-paths.txt) · [逐档结果](workshop.jsonl) | 36 | 36 | 1,504 | 45 | 91 | 36 | 36 |
| 工坊补充组 [清单](workshop-extra-paths.txt) · [逐档结果](workshop-extra.jsonl) | 40 | 32 | 3,686 | 255 | 9 | 40 | 40 |
| 工坊合计 | 76 | 57 | 5,190 | 300 | 100 | 76 | 76 |

阶段 8 包括 `earlier-final-1` 56 份、`native-review` 60 份、`timing-review` 22 份和 `independent-proof` 19 份。原结论为 89 份 PASS、33 份 FAIL、12 份 ERROR、10 份 INCONCLUSIVE 和 13 份仅测量。

工坊主组覆盖甘蔗、史莱姆、熔炉、分类机、刷怪塔和金库。补充组含 `packing` 下的 19 个路径、金库压力场景 13 个、分类机 `auto` 和 `next` 共 7 个、甘蔗 `season` 1 个。76 个路径中 57 份 PASS、18 份 FAIL、1 份 INCONCLUSIVE。按运行号去重后为 38 份 PASS、18 份 FAIL、1 份 INCONCLUSIVE，详见[原始汇总](summary.json)的 `workshopByDistinctRun`。

## 如何读这些结果

- [批处理原稿](replay/Batch.java.txt)对同一组蓝图、场景和观测建立两个独立的 `Judge`。一次关闭收集，一次调用 `collectExplanations()`，各执行一次 `evaluate()`。`identical` 记录两份返回 JSON 的结构相等性。`explanations(saved)` 从已完成的第二次求值提取事实。
- `differences` 比对封存报告的 `diagnostics`、`checks`、`metrics`、`status`、`unexecuted`、`uncovered`、`measurementOnly`、`complete`。相等时省略该字段。汇总中的 `identityFields` 只列出身份键，批处理未逐项比对这些键。这里也没有对原档做字节级比较。
- `bound` 计入带单个 `planCheckIndex` 的问题和指标。`actionReads` 统计读集中带 `evaluationIndex` 的条目。`gaps` 只列问题或指标所带的缺口原因，按原因去重。`explanationBytes` 是这次导出的解释对象紧凑序列化后的 UTF-8 字节数。
- 以下片段来自当时单档导出的判定解释或批处理原行，保留原字段。报告、计划、指标的索引从 0 开始，文件行号从 1 开始。片段与批处理分别留存，不能据片段的格式或大小反推最终 MCP 响应。

## 实际片段

### D1 熔炉数量

[D1.json](cases/D1.json) 对应 [工坊主组第 14 行](workshop.jsonl)，运行号 `run-5f2b10b4-75a7-4231-87f7-ea395d9f6d7f`。摘取 `run-5f2b10b4-.json` 的 `problems[0]` 和原 `metrics[7]` 至 `metrics[11]`。片段中的指标保留原 `reportMetricIndex`。

`src/smelter.rsl` 第 105 行对应报告检查 4、计划检查 16。`post(641)` 读取 `main` 的局部坐标 `[6,0,0]` 与 `[7,0,0]`，铁锭合计 7，期望 8，差值 −1。指标 11 同时记录了 7。指标 7 至 10 在 `post(181)` 分别读到粗铁 2、2、1、3，局部坐标依次为 `[5,1,2]`、`[6,1,2]`、`[8,1,2]`、`[9,1,2]`。这些读数可用于追查分配情况，仅凭两次快照无法确定最后一件物品的去向。

### D2 金库状态与同源检查

[D2.json](cases/D2.json) 是 `run-97510561-.json` 的完整导出，对应 [工坊主组第 16 行](workshop.jsonl)，运行号 `run-97510561-f3d7-4b5b-82ac-350009ec1697`。`src/vault.rsl` 第 270 行对应报告和计划检查 86。局部 `[1,10,2]` 映射到世界 `[1,90,2]`。`post(390)` 时 `lit` 实测字符串 `"false"`，要求 `"true"`。`STATE_INTERVAL` 记录同值区间从 `pre(388)` 到 `post(391)`，下一次在 `pre(392)` 读到 `"true"`。后来的变化不改变 390 gt 的失败。

[D2-loop.json](cases/D2-loop.json) 摘取另一次运行 `run-d7253912-b33c-4e8b-a571-95d3897fd1c3` 的 15 个问题中的前三个，来自 `run-d7253912-.json` 和 [工坊主组第 4 行](workshop.jsonl)。三项均指向第 117 行、`post(32)`，检查索引分别是 1、4、7，局部坐标分别是 `[5,6,4]`、`[6,6,4]`、`[7,6,4]`。三处均读到空气，方块定义来源保留 `UNKNOWN`。仅用源码行号会混淆这三个检查。

### s05 物流缺口

[s05.json](cases/s05.json) 是 `run-9b7ad2d5-.json` 的完整导出，对应 [工坊主组第 24 行](workshop.jsonl)，运行号 `run-9b7ad2d5-b738-4ff0-9425-bbb45be7b697`。`src/slime.rsl` 第 78 行对应报告检查 1、计划检查 2，原责任字段为 `candidate`，诊断阶段为 `observation`。结果为 `LOGISTICS_GAP`、`INCONCLUSIVE`。

窗口覆盖 0 至 2400 gt，截止 `pre(2400)`，`throughSeq=598`。两处 `UNOBSERVED_CREATION` 分别在 `tick(2217)` 的序号 534 和 `tick(2218)` 的序号 540，涉及 3 个和 5 个史莱姆球。2400 gt 是求值时刻。原问题没有首次违例时间。两个报告指标也引用同一对缺口，不能将这些重复引用累加成新事件，也无法据此确认物品合并等具体原因。

### t02 综合刷怪塔

[t02.jsonl](cases/t02.jsonl) 依次摘自 [工坊主组第 32 行](workshop.jsonl)和[工坊补充组第 32 行](workshop-extra.jsonl)。原工程与 `packing/tower/a01/restored` 中的副本共用运行号 `run-6056f5d2-7db2-4c25-b21a-963bacb3dfd7`。两行均为 PASS、14 条检查、0 个问题、4 个指标。

该运行的历史全轨迹有 **925 处缺口**。这是原轨迹的历史计数，本批逐档结果没有保存全轨迹计数，无法从这两行独立复算 925。这里的 `gaps: []` 只说明本次导出的问题和指标中没有列出缺口原因。

## 复核与重现

只读本目录即可按清单行号查到对应的 `path`、`runId`、判定与比较结果，再按上述索引查看案例。这里收录的是 `.lab/v13/diagnosis` 中已有的回放输出和原稿。没有打包数 GB 的蓝图和观测，也没有重新运行游戏。

如需重新求值，准备独立工作目录，按清单恢复相对路径。每个路径需要原 `candidate.rsbp`、`scenario.json`、`observations.json` 和 `report.json`。清单使用 Windows 路径分隔符。使用与项目构建兼容的 JDK，把同版 `rsl-core`、`rsl-sim` 和 Gson 的已编译类路径放入 `RSL_REPLAY_CP`。在该工作目录中设置 `$evidence` 为本证据目录的绝对路径，再执行下面的 PowerShell 命令。输出写入独立工作目录下的 `.lab/v13/diagnosis`。

```powershell
$out = New-Item -ItemType Directory -Path '.lab/v13/diagnosis' -Force
foreach ($file in 'Batch.java', 'Offline.java', 'summarize.py') {
    Copy-Item -LiteralPath "$evidence/replay/$file.txt" -Destination "$out/$file"
}
foreach ($group in 'archive', 'workshop', 'workshop-extra') {
    $manifest = "$group-paths.txt"
    Copy-Item -LiteralPath "$evidence/$manifest" -Destination "$out/$manifest"
    java -Xmx3G -cp $env:RSL_REPLAY_CP "$out/Batch.java" "$out/$group.jsonl" "$out/$manifest"
    if ($LASTEXITCODE -ne 0) { throw "复判中断 $group" }
}
python "$out/summarize.py"
```

[汇总原稿](replay/summarize.py.txt)核对路径顺序，读取原报告并统计观测文件大小。检查三组输出是否有 `error`、`differences` 或行数变化。单档解释可用[导出原稿](replay/Offline.java.txt)重现，例如 `java -Xmx3G -cp $env:RSL_REPLAY_CP "$out/Offline.java" (Get-Content "$out/workshop-paths.txt")[13]` 可导出 D1，再按上文索引取片段。原稿以目录名前缀命名文件，保留不同版本时应使用各自的独立工作目录。
