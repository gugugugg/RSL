# 从外部客户端到运行结果

[接入步骤](../../../docs/mcp.md) · [54 个工具的实际输入模式](records/release/tools.json) · [逐条复核](../条款对照.md) · [运行记录总表](../README.md)

## 沿一次修复查记录

1. 打开[原程序](../../../examples/twin/src/twin.rsl)，从 [MCP 文档实测](records/tutorial/verification.json) 取第一项的候选、规格与运行号。客户端连续八次启动独立进程，按文档七段请求执行，最后换进程重读任务。
2. [诊断](records/tutorial/diagnosis.json)中第一次违例是 8gt，实际上升是 10gt，求值发生在 12gt。选中世界坐标 `(3,81,2)` 的红石粉，向上游追到 `(2,81,2)` 的中继器，源码是 `src/twin.rsl` 第 27 行的 `b.tail`。在[游戏截图](records/projection/projection-upstream.png)及[同位置的工具返回值](records/projection/verification.json)中可以交叉核对。
3. 对比[修复预览](records/tutorial/draft.json)和[提交结果](records/tutorial/fixed.json)。原机重现失败，修订件在两路均为 8gt 时通过。再用[显式变更预览](records/tutorial/plan.json)和[变更结果](records/tutorial/patched.json)检查同一规格。五个新运行的结论依次为 FAIL、FAIL、PASS、PASS、PASS。原文件未改。
4. 换到[夜航信号源文件](records/stdio/src/night.rsl)，[两次标准输入输出连接](records/stdio/verification.json)只有一次授权修改，目标是拉杆的布尔参数。重连后从编号取回旧任务。把故障报告搭配新候选返回 [CANDIDATE_MISMATCH](records/stdio/mismatch.json)。

## 怎么判断接口是否履行了请求

| 观察内容 | 可以核对的记录 |
|---|---|
| 编译的对象与运行的对象一致 | [无测试、错目标与环境试验](records/groups/verification.json) · [接口重绑](records/bindings/verification.json) · [测试输入和外部条件](records/inputs/verification.json) |
| 选择旧验收的方式与结果一致 | [四入口按规格、运行号各自复测](records/original/verification.json) · [候选和规格交叉试验](records/shared/matrix.json) · [共用、拆分和嵌套角色](records/roles/roles.json) |
| 读操作没有偷偷开始仿真或施工 | [只读请求、数组和共享定义](records/scope/verification.json) · [候选、位置、试次、网络与时间窗](records/reads/verification.json) · [施工会话与修订](records/deployment/verification.json) |
| 断线后还能读取哪些东西 | [跨命令行、Java、Python 和 MCP](records/cross/verification.json) · [分支与执行记录](records/jobs/verification.json) · [同一根任务剩余额度](records/budget/verification.json) |
| 修订是否改变其他要求 | [修好一项又破坏另一项时整组仍失败](records/groups/verification.json) · [实例实现替换](records/replace/verification.json) · [附加探针和补充诊断](../independent/supplement/mcp/summary.json) |
| 失败发生在哪一环 | [现场、证据和设备错误](records/classify/verification.json) · [布局失败前的中间结果](records/pause/verification.json) · [不同档案的原生结果](records/profiles/verification.json) |
| 旧数据是否可继续使用 | [152 份历史结果](records/release/legacy.json) · [原生与时序复判](records/release/rejudge.json) · [蓝图和分节差异](records/archive/verification.json) |
| 版本、包内容与来源 | [交付清单](records/release/manifest.json) · [读取发行目录](records/release/verification.json) · [隔离构建](records/release/rebuild.json) · [两版差异](records/release/package-comparison.json) · [类与文本检查](records/release/scan.json) |

进程结束前已落盘的任务、事件、结果和已结算额度可以按编号重读。进程退出时仍在执行的任务会保留中断状态。重连读取历史记录和启动新试验是两个独立操作。

## 重新编译原工程

从同一份交付 ZIP 解压到独立目录，用现有工程和归档档案重新编译。[33 个工程的 62 项输入](records/release/recompile.json)都生成了静态结果，原修订号、档案号、设计号和规格号逐项核对相同。一次重绑沿用原规格。[13 份非法输入](records/release/invalid.json)均给出预期的诊断码并保留定位信息。

[85 项逻辑检查](records/release/logic-static.json)有 27 项生成实物、3 项得到逻辑表示、55 项按设计拒绝。与[原诊断](../logic/static.json)相比，`Insufficient` 的人类可读消息中六个时序量的显示顺序发生过变化。键值、错误码、文件、行列和阶段相同。接口按字段读取，避免依赖消息内的排列顺序。

## 复测

在仓库根目录使用 JDK 25、PowerShell 7 和 Python 3。每组输出到新目录。第一行命令检查工具包和归档。第二行命令按文档运行客户端，之后再连接一次独立工程。第三行启动多项原生试验，使用[已准备的本机引擎](../../../docs/engine.md)。

```powershell
$kit = (Resolve-Path 'dist/RSL-0.1.0-v1.2-stage8').Path
$run = Join-Path '.lab' ('check-' + [guid]::NewGuid().ToString('N'))
$check = 'evidence/phase8-v12/exercise.py'
python -X utf8 -B $check $kit "$run/base" distribution scope cross
python -X utf8 -B $check $kit "$run/client" tutorial stdio_flow
python -X utf8 -B $check $kit "$run/live" inputs bindings groups selections shared roles original reads budget lesson jobs deploy replace
```

[exercise.py](../exercise.py) 调用本目录的操作脚本，日志写到指定输出目录。校准运行使用 `calibration`，早期记录复判使用 `legacy`。外部模组试验另需编译[对照模组](../construction/modded)并用 `--fixture` 指定对应的运行目录。[collect.py](../collect.py) 供本轮归档使用，读取开发时保留的工作目录。对其他工程复测时直接使用新生成的原始记录。
