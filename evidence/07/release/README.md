# RSL 0.1.0　最终解压包验收

[压缩包](../../../dist/RSL-0.1.0.zip)共 3,954,526 字节、96 个文件。逐项比较归档内容、打包目录和新解压目录，文件内容均相同。[核对清单](packaging.json)同时列出离线虚拟机所用的工具、模组、工程包和引擎清单。成品包含 RSL 模组、内嵌核心及六个工具依赖 JAR，另有示例、标准库、命令脚本、SDK 和说明。游戏本体、存档、运行环境、账号配置均留在包外。

## 可直接重现的结果

| 操作 | 实际结果 | 对应记录 |
|---|---|---|
| 解包并打开文档 | 包内 41 处本地链接可解析。安装清单中的每个文件大小与实物一致 | [整包核对](verification.json) |
| 启动独立 MCP 进程 | 列出 32 个互异工具。逐工程读取入口、编译并从蓝图读回格数，10 个工程均为 `STATIC_OK` | [工具表](tools.json) · [工程与候选编号](verification.json) |
| 查询故障候选 | A 为 8gt、B 为 10gt，`FAIL`。四个入口定位到 `src/twin.rsl` 第 27 行第 23 列的 `b.tail` | [CLI](twin-fail/cli-results.json) · [Java](twin-fail/java-results.json) · [Python](twin-fail/sdk-results.json) · [MCP](twin-fail/mcp-results.json) |
| 查询修复候选 | A、B 均为 8gt，`PASS`。同一原规格、相同采样边界。各入口读回的候选、判定、扣除预热后的 26 个边界及来源一致 | [CLI](twin-pass/cli-results.json) · [Java](twin-pass/java-results.json) · [Python](twin-pass/sdk-results.json) · [MCP](twin-pass/mcp-results.json) |
| 在游戏中载入 | 加载发行 JAR 和内嵌核心，未加载工程源集。选中输出粉线并追到上游中继器。错误运行号或规格号均被拒绝 | [非开发客户端](../../02/ui/production/verification.json) · [故障波形](../../02/ui/production/sidecar-valid-wave.png) · [开发环境](../../02/ui/final/verification.json) |
| 用工具包启动十个测试体 | 七组通过，错误库存与反序两组按预期失败，一组仅测量。删除中间事件、末事件或边界后，三次复判均为 `INCONCLUSIVE` | [运行汇总](../../05/testbenches/release/review.json) · [缺记录复判](../../05/testbenches/release/missing-records.json) |
| 从锁定包离线导入并实测 | 两个独立系统分别生成新运行号。与包内观测逐项相同，双路均 8gt | [Windows](../archive/release/comparison.json) · [断网 Linux 虚拟机](../archive/guest/README.md) |

读取候选和报告的步骤使用原始记录。另行启动的 GameTest 负责采集新数据。十个测试体中的实体场景按源码切到普通难度，运行档案报告了[与默认和平难度的差异](../../05/testbenches/release/Entity/profile-check.json)。其余实际设置按每个运行目录下的 `profile-check.json` 回查。

## 在解压包上执行自动修复

**重布。** [两次独立自动改线](route/verification.json)使用发行包内的 `crossbar`、模组、工具和标准库。[上一阶段的开发档案规格](route/previous-job.json)在启动仿真前被拒绝，返回 `CHANGED_SPEC`。复验器先按发行档案生成两份新规格，只允许与第四阶段的 `profileId` 和关联 `specId` 不同，逐项比对其余输入、窗口、断言和干扰。每次改线前后使用同一份发行规格，保持方块清单、端口、激励和改动表与第四阶段对应方案相同。

| 干扰 | 首测失败 | 改动 | 新世界复测 | 使用预算 |
|---|---:|---|---:|---:|
| X0 | 18 / 576 | 22 格，冻结 15 路 | 576 / 576 通过 | 2,056 |
| X4 | 18 / 576 | 22 格，冻结 15 路 | 576 / 576 通过 | 2,058 |

另给 X0 分配 2,055 单位。生成子候选后不足以完成全部复验，返回 `BUDGET_EXHAUSTED`，仅保留已完成工作。[五次运行和三个任务](route/runs.zip)按任务号和运行号保存夹具、候选和轨迹。汇总中的 `summary` 路径相对于该 ZIP 根目录。

**替换实现。** [元件修复](implementation/verification.json)只修改 `src/pair.rsl` 第 29 行的实例 b，从 `Slow` 切换到 `Fast`。[两格物理变动](implementation/repair.json)后，时序 7 项和通道隔离 5 项均通过。原工程未修改。错误实例、越权实现、过期修订、改动判据、篡改报告、无可替换实现和两种预算限制均得到对应结果。实现替换的报告使用归档内相对路径。四次运行的归档目录以各自的运行号命名，[初始故障](implementation/runs/run-238041cb-56f6-4527-9c1d-c815b91deeaf/report.json)与[最终候选](implementation/candidate-1/candidate.rsbp)均保留。以上两个实验没有调用模型。

## 从源工程复跑

在根目录使用 PowerShell 7.2、JDK 25 和 Python 3.10 以上版本。先把压缩包解到新目录。最后三项需要已配置的[本机引擎](../../../docs/engine.md)。`-Packaged` 只编译验证程序，编译器、工具等全部从解压目录加载。验证输出会写进新的工作目录，元件替换的运行记录保存在该解压副本的 `out` 下。

```powershell
$work = ".lab/verify-$([guid]::NewGuid().ToString('N'))"
Expand-Archive -LiteralPath dist/RSL-0.1.0.zip -DestinationPath $work
$kit = (Resolve-Path "$work/RSL-0.1.0").Path
python scripts/verify_release.py $kit "$work/results"
python scripts/verify_testbenches.py $kit "$work/benches"
./scripts/verify_route_repair.ps1 -Release $kit -Packaged
./scripts/verify_implementation.ps1 -RslRoot $kit -WorkRoot "$work/implementations"
```

只读检查可参考[七阶段验收记录](../../../阶段验收记录.md)。
