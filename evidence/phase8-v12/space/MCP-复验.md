# A01 语言与空间复验

本轮使用 Minecraft 26.4.1、JDK 25 和随包档案 `rsl-71a06255-2532-3066-8d08-f4e0813805ac`。所有步骤均由本机脚本执行。旧记录保留在 [原始说明](README.md) 中列出的目录。

## 版本与原件

| 执行目录 | 本轮使用的内容 | 核对记录 |
|---|---|---|
| `terminal-kit` | 保留旧版蓝图、边界和诊断作为基准 | [旧版汇总](records/terminal/summary.json) |
| `terminal-mcp` | 重新编译、坐标转换、七项独立试验的候选和服务端运行 | [包内文件对照](records/mcp/pairing.json) 与 [静态对照](records/mcp/pair-check.json) |
| `terminal-rsl` | 最终包重新编译、命令行和 MCP 查询、施工端读取三份原件 | [包内文件对照](records/rsl/pairing.json) 与 [静态对照](records/rsl/pair-check.json) |

后两个包各有 135 个文件，131 个逐字节相同。差异位于 `docs/sdk.md`、`docs/tools.md`、`manifest.json` 的文件清单和工具库中的 `PatchPlan.class`、`RslApi.class`。发行包的核心库、编译器、仿真库和原生模组逐字节一致。原生试验直接使用 `terminal-mcp` 的运行记录，施工端保留候选编号。

## 编译与定位

两轮各有 78 个正常入口和 97 个按预期拒绝的入口。正常例经过结构、逻辑和布局检查点恢复，再物化并读回蓝图。对照 [最终明细](records/rsl/terminal/assembly/results.json) 与 [上一轮明细](records/mcp/terminal/assembly/results.json) 时，仅排除正常例的 `candidateId`、`worldmat.newCandidate` 和 `header.header.candidateId`。两轮的设计编号、诊断、来源和坐标结果相同。[分区边界表](records/rsl/terminal/boundaries.md) 与旧版内容逐字节相同。

| 样例 | 可复查结果 |
|---|---|
| `six`、`header` | 六体工程编译通过。测试头把被测中继器由 1 档改为 3 档，参考路保持 4 档。 |
| `badpos`、`cycle`、`private`、`foreign` | 两位置相加定位到第 8 行第 22 列，构造循环定位到第 3 行第 24 列。私有格访问和越权装载分别定位到第 9 行第 5 列和第 6 行第 5 列。 |
| `face`、`orientations` | 侧置粉线定位到第 15 行第 5 列。自由样件核对 24 组正交轴，每组分别检查无镜像和沿 X、Y、Z 镜像，共 96 种姿态、384 格往返。 |
| `itercart`、`cascade`、`cascade16` | 纯实体阵列有 4 个实体、0 个固定格，初装范围为 `(-1,0,-1)` 至 `(6,0,0)`。只允许 X 到 14 时，第 25 行第 1 列报告 `(15,0,0)` 越界。放宽至 15 后，分区最大格为 `(15,1,0)`。 |

用原脚本复跑时，从工程根目录执行。将 `$kit` 设为解压后含 `tools/lib` 的目录，`$work` 设为新的输出位置。对照旧档案时可追加 `--legacy <旧档案路径>`。

```powershell
$kit = (Resolve-Path '.lab/phase8-v12/terminal-rsl').Path
$space = 'evidence/phase8-v12/space'
$work = '.lab/phase8-v12/space/another-run'
$profile = Join-Path $kit 'examples/twin/profiles/lab-fabric.json'
python -X utf8 -B "$space/verify.py" --kit $kit --profile $profile --results "$work/static"
```

## MCP 坐标查询

[实际标准流记录](records/rsl/space-resolve.json) 保存初始化、`tools/list` 返回的 `space_resolve` 参数模式和每次查询。四次查询均返回 `SPACE_OK`，结构化内容和文本解析结果与同一蓝图的命令行输出逐字段一致。

从 [最终样件](records/rsl/terminal/fixtures.zip) 解压 `bearing/candidate.rsbp`，或读取上一步 `$work/static/bearing.json` 中的 `blueprint`。按发行包的 `docs/mcp.md` 启动标准流服务并初始化。将记录中各个 `calls[].request.params.arguments.blueprint` 替换为该蓝图的绝对路径，依次发送 `calls[].request`。重新编译会产生新候选编号。

- 格点从 `arm.leaf` 的 `(3,0,1)` 到分区 `(-1,-1,-18)`，再到世界 `(-480,68,19)`，反查命中同一玻璃格。
- 连续点从 `(-2.25,1.5,-4.5)` 到 `(-485.25,69.5,13.5)`，反查还原原点和速度 `(1,-2,3)`。
- 反查整数格时按 X、Y、Z 传入数组 `[-480,68,19]` 或逗号分隔字符串。把返回的坐标对象直接传给 `world` 会收到 `INVALID_ARGUMENT`，见 `objectInsteadOfArray`。

## 原生试验与施工联测

[三份原件比对](records/mcp/linked-final.json) 来自原生试验和 [施工记录](../construction/records/stage8-mcp/)。下表列出候选编号前八位。三份原生归档中的 `candidate.rsbp` 与下表对应的施工蓝图[逐字节相同](records/mcp/shared-blueprints.json)。

| 试验 | 候选号 | 施工蓝图 | 观察结果 |
|---|---|---|---|
| [四端](records/mcp/terminal-grid/summary.json) | `8296f1a1` | `yard/PulseRack.rsbp` | 6 项断言通过。两侧主世界支撑格为 `(201,80,-80)` 和 `(-199,80,80)`，两侧下界玻璃格为 `(99,65,-39)` 和 `(-101,65,41)`。同维重叠被拒绝，异维同坐标可分别挂载。 |
| [重开](records/mcp/terminal-reopen/summary.json) | `059df9b7` | `yard/reopen.rsbp` | 16 项断言通过。两轮开始时下界木桶槽 7 各有 8 枚金锭。首轮注入的临时矿车与 6 颗钻石没有进入第二轮初装和施工计划。 |
| [货运](records/mcp/terminal-freight/summary.json) | `a982a6ce` | `freight/Pair.rsbp` | 6 项断言通过。双桶、双车和两堆钻石按实体路径对应。施工转向后，两辆车的横向速度分别为负 X 与正 X，朝向分别为 −90° 和 +90°。 |

施工现场另核对了批准清障后清除 1 格、未定义格保留原金块、预留格被占时单列阻塞。木桶槽 12 的 64 颗钻石保留后，比较器实际输出 1。

可用现有脚本离线复查归档。从工程根目录运行以下命令，先沿用上面的 `$space` 和 `$work`。

```powershell
$records = "$space/records/mcp"
$sites = 'evidence/phase8-v12/construction/records/stage8-mcp'
python -X utf8 -B "$space/verify_worksite.py" --grid "$records/terminal-grid" --reopen "$records/terminal-reopen" --freight "$records/terminal-freight" --yard "$sites/yard" --worksite "$sites/freight/worksite.json" --same-candidate --out "$work/recheck-linked.json"
```

## 挂载与拒绝记录

[运行总表](records/mcp/terminal-runs.json) 关联了 7 个独立运行编号。6 个正常试验合计 37 项断言通过。第 7 个试验专门验证场地拒绝，保留原始错误状态。

- [原挂载](records/mcp/terminal-world/summary.json) 和 [平移后](records/mcp/terminal-moved/summary.json) 分别读到世界格 `(-33,74,19)` 和 `(-12,74,19)` 的石块。两次分区格均为 `(-1,0,2)`。两份蓝图除了清单中的候选编号，所有条目相同。
- [世界坐标运算](records/mcp/terminal-worldops/summary.json) 通过 4 项断言，包含两点之差和短路条件。
- [拒绝记录](records/mcp/terminal-reject/test.json) 的运行编号是 `run-41a75da0-0732-4d0c-9737-0f8f7993f75c`。试验把 `src/world.rsl` 第 7 行改为 `world(self[-2,0,0]).x > 0`，实际 X 为 −33。[场地记录](records/mcp/terminal-reject/site.json) 给出 `FAIL`，安装阶段返回 `ERROR`、`SITE_FAIL`，责任归属 `environment`。

复核已保存的试验与施工编号时运行下行。脚本还验证移动前后蓝图内容、实际方块、拒绝原因及同一份场地证据。

```powershell
python -X utf8 -B "$space/verify_records.py" --records "$records" --out "$work/recheck-runs.json"
```

如需重新执行原生试验，按[原生安装与场地](README.md#原生安装与场地)的命令使用新的输出目录。联测三项先 `--prepare-only`，再由同一个包 `--resume`，并把同一份候选传给施工。重新复查本轮使用的两个包时，编译与试验指定 `terminal-mcp`，施工的 `--kit` 指定 `terminal-rsl`。
