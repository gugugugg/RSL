# 盐场出货印的修复与取证

[预先写下的判据](plan.md)和[原工程](seal/src/gantry.rsl)定义了出货时钟与可接受的释放窗口。测试只从交付包取得目标版本档案，不依赖元件库或样例工程。通过 `rsl.bat api` 选择工程和规格，通过 [MCP 客户端](repair_mcp.py)诊断、预览和执行修复，最后从两个入口分别复核同一批报告。

## 联测包实测

本轮使用 `terminal-mcp` 采集，已用[正式工具包复判](../final/verification.json)全部原件。

[本轮记录](mcp/summary.json)以 `spec-9b1cd2aa` 为原组，文中只写标识符前缀。原组 `run-2046b873` 的第 0、2 项分别是 `run-2094f6a4` 和 `run-691e8ad6`。两项的条件相同，各有独立运行号和推进凭据。它们都应在 6gt 上升，实测在 8gt 上升，12gt 判定失败。中间的安全窗口检查通过。

从第 0 项的运行号读取故障前后 4 至 12gt 的两个采样阶段。MCP 给出的输出世界坐标为 `(-32,83,49)`，追过三格红石粉后，定位到 `(-29,83,49)` 的中继器及 [gantry.rsl 第 15 行](seal/src/gantry.rsl#L15) 的 `chute.dwell`。附加探针 `run-991a51d8` 在 12gt 的 post 采样中实测到 3 档。另一个用例 `run-feb6f13c` 将申请从 0gt 推迟到 2gt，输出在 10gt 上升。

MCP 根任务 `job-78fb816a` 采用预览 `proposal-93115b35`。先复现原组，再把 `chute.dwell` 调到 2rt。预览和实际变更均仅涉及机器坐标 `(8,1,-4)` 的中继器档位。三组共 9 份成员报告，运行号和推进凭据分别互异。

| 按同一规格执行的组 | 准时出货① | 安全窗口 | 准时出货② |
|---|---|---|---|
| 原始故障 `run-2046b873` | 8gt，失败 | 通过 | 8gt，失败 |
| 复现故障 `run-9836bf16` | 8gt，失败 | 通过 | 8gt，失败 |
| 新候选 `run-60fa31a9` | 6gt，通过 | 通过 | 6gt，通过 |

新候选上的旧档位检查 `run-77542672` 要求 3 档，探针读到 2 档，按预期失败。延迟送料 `run-7664430a` 在 8gt 上升，10 至 14gt 持续释放，通过。由第 2 项 `run-9c06a27c` 的 pre(3) 快照恢复出 `run-87416665`，结果为 `L3 MATCH`，保留原规格和成员位置。

| 交给 `acceptance_review` 的原组记录 | 识别到的独立成员 | 缺项 | CLI 与 MCP 结果 |
|---|---:|---|---|
| 扣下第二次准时检查 | 2 | 序号 2 | `INCONCLUSIVE` |
| 扣下安全窗口检查 | 2 | 序号 1 | `INCONCLUSIVE` |
| 交回完整新候选组 | 3 | 无 | `PASS` |

三次都额外交入了第一份准时检查、旧候选的安全窗口、上述两份诊断和恢复记录。重复项记为 `DUPLICATE_RUN`，恢复项记为 `BRANCH`。旧候选、附加检查分列，保留各自的通过与失败。按原规格号和新组末项运行号两次回查，原断言、修订和成员均未改变。

[原始记录压缩包](mcp/records.zip)含请求、响应、运行凭据、历史和观测。共执行 14 次原生运行，推进 312gt。其中 9 次对应表中的三组，4 次为独立诊断，1 次为快照恢复。新候选的原组验收共计 3 项，三次离线复核均未增加样本。

## 复跑

自己的工作副本和运行数据写在仓库的 `.lab/phase8-v12/unseen-supp/<label>`。从仓库根目录用 PowerShell 调用[核查脚本](verify.py)。下列路径指向本机已有的离线引擎和工具包，换机器时按实际位置修改。

```powershell
$kit = 'dist/RSL-0.1.0-v1.2-stage8'
$env:JAVA_HOME = 'C:\Program Files\Eclipse Adoptium\jdk-25.0.2.10-hotspot'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
$env:RSL_ENGINE_HOME = Join-Path $PWD '.lab/engine-portable-test/备用引擎'
$label = 'salt-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
python -B evidence/phase8-v12/independent/supplement/verify.py $kit --label $label
```

共享开发机使用 `.lab/phase8-v12/lane.py` 给原生测量排队。用 `--through freeze` 可单做静态冻结。保持同一标签可接着执行已有检查，换标签会重新测量。脚本把清单和所列文件逐一比对，保留每轮的命令、请求、结果和原始观测。

## 怎么判断

1. 用 `design_compile` 选实物，`spec_freeze` 冻结 `all` 下的 `DispatchTime`、`SafeWindow`、`DispatchTime` 三个位置。两个同名位置执行相同的检查，但各自都必须拿到独立运行号和原生推进凭据。
2. 用 `sim_run` 执行原组，把第一项运行号交给 `design_diagnose`。在失败窗口内查看端口、相位、上游实物和参数来源。
3. 保留原工程，在诊断副本的源码末尾添加[两项检查](inspect.rsl)。分别用 `spec_freeze` 冻结为独立规格。将两个规格文件交回原工程，使用同一份已保存的候选执行。探针读两格内部状态，附加用例改变输入时刻。
4. 对原组调用 `design_repair_preview` 和 `design_repair`，传预览给出的 `proposalId`。使用 `job_status` 跟踪同一根任务，再从 `job_result` 取得结果，逐格比较预览和实改。核对原机复现、新机整组测量中的运行号、候选、判据和费用。再把两个独立规格用于新候选，从新机原组的第三份记录调用 `history_restore`。
5. 从 CLI 和 MCP 分别调用 `acceptance_review`。先扣下新机第二份准时样本，再换成扣下安全窗口。两种情况下都交入重复的准时样本、旧机已过的安全窗口、两份新机诊断和恢复记录。最后交回整组。按 `unexecuted` 核对缺哪个位置，`supplemental` 查看附加用例，`excluded` 查看被排除的重复和恢复记录，`previousCandidates` 查看旧机结果。离线复核的 `freshRuns` 应一直为 0。
