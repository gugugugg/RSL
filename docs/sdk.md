# RSL 本地工具与 Python SDK

用 `client.logic_preview(project, test)` [逐拍预演源码](v14.md)。编译后，用 `client.circuit_preview(project, candidate_id, spec_id)` [检查接线后的信号](circuit-preview.md)。两种请求都返回任务，分别用 `client.job_result` 的 `view="logic"` 或 `view="circuit"` 读取。导出含原版记录的工程时，可用 `client.project_export(..., compact=True)` [只携带一份压缩观测](packages.md#携带蓝图与验收记录)。

在工程根目录运行。已构建的工具需要 Java 25，Python 3.10 或更新版本即可直接导入 `sdk/python/rsl.py`，只用标准库。接入外部客户端、查看工具模式与复验补丁的完整示例见 [MCP 工作流](mcp.md)。

```powershell
$env:JAVA_HOME = 'C:\Program Files\Eclipse Adoptium\jdk-25.0.2.10-hotspot'
$env:PYTHONPATH = (Resolve-Path 'sdk/python').Path
```

`Client()` 优先使用环境变量 `RSL_BIN` 指向的启动器。Windows 下接着查找仓库根目录的 `rsl.bat`，然后依次尝试 `rsl-tools/build/install/rsl/lib/` 的 Java 类路径和 PATH 里的启动器。从发行包根目录启动 Java 时，也可以传入 `Client(["java", "-cp", "tools/lib/*", "dev.rsl.tools.Main"])`。从源码工程调用时把类路径换成 `rsl-tools/build/install/rsl/lib/*`。命令末尾的 `serve` 或 `mcp` 由 SDK 添加。若提供 `cwd`，Java 进程以它为工作目录。

查看[分次摘要、失败解释与局部取证](v13.md)，可从一次提交定位到具体试次及原生记录。

## 传入测试参数并核对蓝图

从解压后的工具包根目录运行。将 `Client()` 改为 `Client(mcp=True)` 可用 MCP 执行相同的查询和编译。

```python
from pathlib import Path
from rsl import Client

project = Path("examples/bank").resolve()
args = dict(project=project, test="FirstLane", test_parameters={"sizeLimit": 6})
with Client() as client:
    checked = client.design_check(**args, ast=True)
    compiled = client.design_compile(**args)
    print(checked["ast"]["src/bank.rsl"]["module"], compiled["cells"])
    print(compiled["parameterOrigins"], compiled["specId"])
    verdict = client.call("profile_compare", blueprint=compiled["blueprint"],
                          profile=project / "profiles/lab-fabric.json")
    print(verdict["status"])
```

这里得到 `lesson.bank`、48 格和 `COMPATIBLE`。`parameters` 用于目标形参，`test_parameters` 用于测试形参。直接发送工具请求时，测试参数字段名是 `testParameters`。新测试与冻结规格的使用区别见[阵列示例](stage1.md)。

## 用已有报告查找末级中继器

将下面路径替换为同一轮的候选和验收报告，保留[完整运行目录](history.md)。工具按记录读取 `history.rsev` 内嵌的观测或旧版 `observations.json`。

```python
from rsl import Client

blueprint = "preview/twin-fail.rsbp"
report = "preview/twin-fail.rsbp.files/report.json"
with Client(journal="out/sdk-messages.jsonl") as client:
    result = client.design_query(blueprint, report=report, port="outB")
    print(result["candidateId"], result["specId"], result["status"])
    print(client.trace_read(report, port="outB", start=0, end=12))
    print(client.source_locate(blueprint, instance="b.path.bed", pos=[2, 1, 0]))
```

`instance` 指定实例局部坐标系。对该样例，省略 `instance` 时传入机器格位 `[2, 1, 2]`。`FAIL` 是测得的断言结果。传输失败或工具调用错误抛出 `RslError`，结构化错误位于 `error` 属性。成功读取的运行报告也可能有 `status=ERROR`，例如测试要求的输入没有生效。此时 SDK 返回带运行号和检查明细的报告。只有显式传入 `journal` 才逐行追加请求和响应，记录包含操作参数、文件路径及返回的内容。

将 `Client()` 改成 `Client(mcp=True)` 即可从独立 MCP 进程读取相同内容。`client.tools()` 返回当前工具的描述和输入模式，`client.call("操作名", 参数字典)` 可调用其余操作。

## 对照两个独立进程

```powershell
python sdk/python/verify_a02.py --blueprint preview/twin-fail.rsbp --report preview/twin-fail.rsbp.files/report.json --out out/twin/clients
```

该脚本各启动一次 `serve` 和 `mcp`，核对蓝图清单与报告中的候选号、规格号和判定结果，再比较两个进程返回的端口诊断、0 至 12 刻轨迹及来源。输出目录包含 `sdk-messages.jsonl`、`mcp-messages.jsonl` 以及两份 `*-results.json`。对不同候选分别指定输出目录。自定义启动命令时在最后附加 `--command java -cp "本地类路径" dev.rsl.tools.Main`。

在[实验归档](https://github.com/gugugugg/RSL/tree/v1.4-preview.1)的源码根目录，还可以复跑 TwinDelay 原始、修改判据、修复后三组候选。加上 `--split` 按传输方式及候选目录分开保存。

```powershell
foreach ($case in 'twin', 'tamper', 'repair') {
    $dir = "evidence/02/release/$case"
    python sdk/python/verify_a02.py --blueprint "$dir/candidate.rsbp" --report "$dir/report.json" --out .lab/interface-recheck --split
    if ($LASTEXITCODE) { throw "Verification failed for $case" }
}
```

若本机已安装独立的 Python MCP 客户端，还可运行 `python evidence/07/interfaces/mcp/check_client.py`。此脚本通过 `rsl.bat mcp` 比较三份蓝图的查询、轨迹和定位结果，使用 `mcp` 提供的客户端实现。外部程序若限制子进程环境变量，需显式传递指向 JDK 25 的 `JAVA_HOME`。

## 本地协议

`rsl serve` 使用逐行 UTF-8 JSON。每个请求带 `schema: 1`、字符串或整型 `id`、`op` 与对象 `args`。响应原样返回 `id`，`ok` 为真时读取 `result`，否则读取 `error.code` 与 `error.message`。

```json
{"schema":1,"id":1,"op":"source_locate","args":{"blueprint":"out/twin/candidate.rsbp","instance":"b.path.bed","pos":[2,1,0]}}
```

`rsl mcp` 使用 [MCP 标准输入输出传输](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/stdio)。使用 [2025-11-25 初始化流程](https://modelcontextprotocol.io/specification/2025-11-25/basic/lifecycle) 的客户端依次发送 `initialize` 和 `notifications/initialized`。按 [2026-07-28 版本规则](https://modelcontextprotocol.io/specification/2026-07-28/basic/versioning) 工作的客户端可直接带每请求元数据访问 `server/discover` 和工具。`tools/list` 提供输入模式，`tools/call` 的 `params.name` 对应操作，`params.arguments` 对应 `args`。服务返回文本与支持版本上的 `structuredContent`，工具执行错误设置 `isError`。关闭标准输入可结束进程。

| 用途 | 操作 |
|---|---|
| 工程与元件 | `project_inspect`、`project_export`、`project_import`、`lock_preview`、`lock_update`、`library_search`、`library_compare` |
| 编译 | `design_check`、`design_compile`、`design_ir`、`design_optimize`、`profile_compare`、`reuse_check` |
| 预演与预检 | `logic_preview`、`circuit_preview` |
| 验收与仿真 | `spec_freeze`、`spec_read`、`acceptance_review`、`sim_run`、`sim_batch`、`sim_branch` |
| 蓝图与证据 | `blueprint_read`、`design_diff`、`design_query`、`trace_read`、`source_locate`、`profile_compare`、`reuse_check` |
| 修订 | `design_patch_preview`、`design_patch`、`candidate_save` |
| 诊断与修复 | `design_diagnose`、`design_repair_preview`、`design_repair`、`design_route_repair`、`design_impl_repair` |
| 空间与实物 | `space_resolve`、`installation_read`、`deployment_view` |
| 历史与统计 | `history_show`、`history_compare`、`history_restore`、`logistics_review`、`farm_statistics` |
| 部署 | `projection_preview`、`build_plan`、`build_status`、`build_apply`、`build_resume` |
| 任务 | `job_status`、`job_events`、`job_pause`、`job_resume`、`job_cancel`、`job_result` |

每个操作均有同名 Python 方法。Python 关键字使用下划线，如 `job_id`、`base_revision` 和 `part_id`。使用 `call` 传字典时保留协议名 `jobId`、`baseRevision` 和 `partId`。切分轨迹时可向 `trace_read` 传入 `trial` 和 `limit`，将响应中的 `next` 作为下一次的 `offset`。未返回 `next` 表示读完。报告和原始观测的运行号、规格及候选必须一致。

`library_search` 支持运行条件列表 `conditions`、形状 `shape`、尺寸上限 `max_width`、`max_height`、`max_depth`、延时上限 `max_delay_gt` 和版本要求 `interface_version`、`package_version`。默认只检索正式元件，显式传入 `include_candidates=True` 可查看尚未提升的候选。

`design_patch` 需要父候选 `blueprint`、基准修订 `base_revision` 和已获授权的字面量改动，例如 `changes=[{"path":"b.tail","before":"3rt","value":"2rt"}]`。提交时可额外指定原验收规格 `spec`。返回的候选仍须用原规格验证。读取已有报告并按原始观测重新判定时，传入 `client.sim_run(blueprint, report=report)`。

启动新仿真时可传入 `debug={"speed": 1, "breakpoints": [{"port": "outB", "kind": "power"}]}`。调试器按事件字段匹配，在本刻采样完成后暂停。运行目录中的 `live.json` 记录停点和触发事件。

`client.project_inspect(project)` 返回可调整的参数、网络与实现。已有失败报告时，调用 `client.design_diagnose(project=project, report=report)` 查看诊断。多角色组可用 `role` 选定机器，也可显式传入 `blueprint`。用 `design_repair_preview` 检查 `lastPreview.changes`、`physicalChanges` 与 `applicable`。提交 `design_repair` 时，Python 方法传 `proposal_id=draft["lastPreview"]["proposalId"]` 和 `root_job_id=draft["rootJobId"]`，保持原来的 `actor` 与 `authorization`。调用返回任务号，读取任务结果里的 `attempts` 可区分原机复现和新候选复验。[MCP 工作流](mcp.md)给出完整代码。

游戏内投影预览 `projection_preview`、施工计划与执行需传入 `sessionId`，指向已授权的本机 `grantFile` 路径。实际施工与恢复同时传 `placementId` 和 `planRevision`，由游戏端核对权限。`count` 指定本次执行的步骤数。只查看当前施工状态可使用 `build_status`。这些字段在 Python 方法中写作 `session_id`、`placement_id`、`plan_revision` 和 `count`。

## 按原组复测

下例在已准备好[本机引擎](engine.md)的解压目录中运行。换用 `Client(mcp=True)` 可以通过 MCP 完成同样的工作。

```python
import time
from rsl import Client

p = "examples/retake"
with Client() as client:
    b = client.design_compile(project=p, test="field.delay.Arrival")
    g = client.spec_freeze(b["candidateId"], project=p, revision=b["revision"],
                           tests=["field.delay.Arrival", "field.delay.Quiescent"])
    job = client.sim_run(b["candidateId"], project=p, spec_id=g["specId"],
                         budget={"work": 10000, "simulationTicks": 96}, offline=True)
    while not client.job_status(job["jobId"])["done"]:
        time.sleep(0.5)
    state = client.job_result(job["jobId"])
    print(state["budget"])
    if state.get("result", {}).get("members"):
        run = state["result"]["members"][1]["runId"]
        same = client.spec_read(project=p, spec_from_run=run)
        print(same["specId"], same["rule"])
```

要让新候选按同一组重新运行，将 `sim_run` 的第一个参数换成新候选号，使用 `spec_from_run=run` 代替 `spec_id`。如果是同一委托，传入 `root_job_id=job["jobId"]`。只看旧结果用 `report=run`。多角色时可传 `bindings`，每个键对应一个已冻结的角色。Java 使用 `RslApi.execute` 同步执行，或用 `RslApi.call` 提交后台工作。参见[完整教程](stage2.md)。

## 区分重判、复核和新运行

- `sim_run(blueprint, report=report, project=project)` 对原始观测求值，维持原运行号。
- `acceptance_review([a, b], project=project, blueprint=blueprint, spec_id=spec)` 对照同一主批次里的新旧实物证据与额外诊断，返回缺项与反例。参见[原组复核](review.md)。
- `sim_run(blueprint, spec_from_run=run, project=project, offline=True)` 使用旧运行的冻结规格新开试验。检查成员的 `runId`、`role` 和 `specId`。

## 长任务

用 `jobId` 跨连接查询。默认把根账本放在工程的 `.rsl/jobs`。使用其他工具目录时传 `project`，或让两端共用 `RSL_STATE_HOME`。`job_events` 首次传 `after=0`，后续用上次返回的 `next`，每条事件带连续递增的 `seq`。`job_pause` 和 `job_cancel` 先提交请求，任务在安全检查点进入 `PAUSED` 或 `CANCELLED`。用 `job_resume` 恢复暂停的搜索。`job_result` 随时返回已保留的 `completed` 子结果，结束后另有 `result` 或 `error`。关闭正在执行的进程后，已记录的工作可查。用 `root_job_id` 续办原任务，保留原总额、已用量、在途分配与截止时间。

```python
job = client.call("design_optimize", project="examples/twin", entry="demo.twin.TwinDelay")
page = client.call("job_events", jobId=job["jobId"], after=0)
more = client.call("job_events", jobId=job["jobId"], after=page["next"])
print(client.call("job_result", jobId=job["jobId"]))
```

`notifications/cancelled` 针对尚未返回的 MCP 请求。已收到 `jobId` 的异步工作由 `job_cancel` 单独管理。
