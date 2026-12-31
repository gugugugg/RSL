# 从外部 MCP 客户端检查并修复 RSL 工程

需要[逐拍预演](v14.md)时，可在编译前调用 `logic_preview`，传入 `project` 和 `test`。把返回的 `rootJobId`、`revision` 与 `profileId` 交给 `design_compile`，沿用同一修订和预算。想检查实际接线时，可从编译开始。

用随包的 [双路延时线](../examples/twin/src/twin.rsl) 跑一遍完整流程。两路都应在第 8 游戏刻上升。初始 B 路晚了 2 刻。最终要看到原机故障复现、新候选按同一规格通过，以及 B 路上游中继器的实际改动。

[v1.3 的三种读取](v13.md)可以直接从原报告定位问题，也可以先按提交查首要问题，再按试次回读局部观测。旧调用省略 `view` 即可。

## 连接工具包

在外部客户端新建一个标准输入输出连接。把工作目录指向解压后的发行包根目录，使用 JDK 25。Windows 上可以让客户端从该目录启动 `rsl.bat mcp`。若客户端直接启动可执行文件，下面给出进程参数。把 `F:/RSL` 换成实际目录，按客户端的配置格式填入。

```json
{
  "command": "java",
  "args": ["-cp", "F:/RSL/tools/lib/*", "dev.rsl.tools.Main", "mcp"],
  "cwd": "F:/RSL",
  "env": {
    "RSL_HOME": "F:/RSL",
    "RSL_LIBRARY": "F:/RSL/library"
  }
}
```

使用客户端已有的 MCP 初始化流程。下面展示 `2025-11-25` 协议的一次交互，每行一个 UTF-8 JSON 消息。等待初始化响应后发送通知。随后用 `tools/list` 核对工具名、`inputSchema` 和必填字段。

```jsonl
{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"rsl-workbench","version":"1.0"}}}
{"jsonrpc":"2.0","method":"notifications/initialized"}
{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}
{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"project_inspect","arguments":{"project":"examples/twin"}}}
{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"library_search","arguments":{"project":"examples/twin","query":"Lane","version":"26.4.1"}}}
```

按 `id` 对应响应。先检查 JSON-RPC 的 `error` 和工具结果的 `isError`。成功时读取 `result.structuredContent`，也可解析 `result.content[0].text` 中的 JSON。一次调用成功返回的报告可能是 `FAIL`，表示被测机器违反了要求。其他协议入口见 [SDK 与原始协议](sdk.md)。

## 查库、静态检查与编译

下面使用发行包自带的 Python SDK 作为 MCP 客户端。它使用 Python 3.10 及以上版本的标准库。从解压目录运行，在同一个 Python 会话中依次执行后面的代码段。只读已有轨迹时可以直接看下一节的预览记录。

```powershell
$env:PYTHONPATH = (Resolve-Path 'sdk/python').Path
```

```python
from pathlib import Path
from rsl import Client

p = str(Path("examples/twin").resolve())
with Client(mcp=True) as c:
    project = c.project_inspect(p)
    print(project["revision"], project["profileId"])
    cards = c.library_search("Lane", project=p, version="26.4.1")
    print(cards["results"])
    inputs = dict(project=p, test="Timing", revision=project["revision"],
                  profile_id=project["profileId"])
    checked = c.design_check(**inputs)
    if checked["status"] != "STATIC_OK":
        raise RuntimeError(checked)
    built = c.design_compile(**inputs)
    if built["status"] != "STATIC_OK":
        raise RuntimeError(built)
    print(built["entry"], built["candidateId"], built["specId"])
    print(c.source_locate(built["blueprint"], project=p,
                          instance="b.path.bed", pos=[2, 1, 0]))
```

`library_search` 先按接口、版本和尺寸等硬条件过滤。可加 `interfaces`、`maxVolume` 或 `maxDelayGt`。按名称比较用 `library_compare`。选定元件后在源码中导入，依赖与锁文件见[元件和交换](packages.md)。`design_check` 静态检查工程，`design_compile` 写出候选蓝图，并按 `Timing` 冻结验收。保存这次返回的 `revision`、`candidateId`、`specId` 和 `blueprint`。工程在检查后变更时，重新读取修订并决定是否重新编译。

## 可选的电路预检

将上一步的 `project`、`candidateId`、`specId` 传给 `circuit_preview`。沿用同一项工作的额度时，带上 `rootJobId`。预检只使用指定的候选和冻结规格，无需再传测试名。可选组件的安装位置由启动 MCP 的进程配置。

等 `job_status` 返回 `done=true`，向 `job_result` 传 `project`、`jobId`、`attempt` 和 `view="circuit"`。先看 `complete`、`firstUncovered` 和 `firstMismatch`，再翻阅 `checks`。预检的 `verdict` 为空，正式测试仍需单独请求 `sim_run`。参见[安装、示例代码和分页](circuit-preview.md)。

## 读取报告与实际信号

已有随包记录时可立即查看。下面三项只读取原始证据，不启动 Minecraft。

```python
from rsl import Client

with Client(mcp=True) as c:
    bp = "preview/twin-fail.rsbp"
    report = bp + ".files/report.json"
    print(c.design_query(bp, report=report, port="outB")["diagnostics"])
    print(c.trace_read(report, port="outB", start=8, end=10))
    print(c.sim_run(bp, report=report)["status"])
```

第 8、9 刻 B 路仍为 0，第 10 刻才为 15。发送原始 MCP 参数时，时间范围写为 `"from":8,"to":10`。长轨迹用 `limit` 和 `offset` 分页，将返回的 `next` 作为下一次的 `offset`。整组报告先选 `members` 中相应角色和试次，再取成员运行号查轨迹。

## 新开一次试验

先按[引擎说明](engine.md)准备本机的原生运行依赖。`offline=True` 仍会运行独立的本地游戏世界。下列代码沿用第一节编译得到的 `p` 和 `built`。新仿真返回 `jobId`。在任务结束前保持执行进程存活，用 `job_status` 和 `job_result` 读取结果。

```python
import time

def completed(c, job):
    key = job["jobId"]
    while not c.job_status(key, project=p)["done"]:
        time.sleep(0.5)
    record = c.job_result(key, project=p)
    if "result" not in record:
        raise RuntimeError(record)
    return record["result"]

with Client(mcp=True) as c:
    job = c.sim_run(built["blueprint"], project=p, spec_id=built["specId"],
                    root_job_id=built["rootJobId"], offline=True)
    old = completed(c, job)
    print(old["runId"], old["status"], old["report"])
    selected = dict(project=p, report=old["report"], blueprint=built["blueprint"])
    diagnosis = c.call("design_diagnose", selected)
    print(diagnosis["diagnostics"])
    print(diagnosis.get("location"), diagnosis.get("trace"))
```

原机应出现 `TIMING_LATE`。`design_diagnose` 读取原始报告与观测。`project` 和 `report` 必填，`report` 可填运行号或报告路径。能从报告确定候选时可省略 `blueprint`。多角色验收可用 `role` 指明目标。判断依据不完整时先查看诊断与缺项。

## 预览、提交与复验

本例的 [rsl.toml](../examples/twin/rsl.toml) 只允许调整 `b.tail`。调用方还可以用 `authorization.paths` 缩小范围。保持 `actor`、授权、原报告、候选和根任务一致。预览返回 `PREVIEW` 后，查看 `lastPreview` 中的具体变更。本例应只改变机器格 `(2,1,2)` 的中继器，将 `delay` 从 3 调到 2。

```python
scope = dict(selected, actor="local", authorization={"paths": ["b.tail"]},
             rootJobId=built["rootJobId"])
with Client(mcp=True) as c:
    draft = c.call("design_repair_preview", scope)
    if draft.get("status") != "PREVIEW":
        raise RuntimeError(draft)
    patch = draft["lastPreview"]
    print(patch["changes"], patch["physicalChanges"])
    print(patch["applicable"], patch["proposalId"])
```

确认变更符合目标后再执行以下代码。`design_repair` 先重新运行原机，复现同一个故障后生成副本并按原规格复验。原机未复现、授权变动或预算不足时，查看 `stopReason`、`patchError` 和已完成的 `attempts`，不要将部分结果当作通过。

```python
if not patch["applicable"]:
    raise RuntimeError(patch)
request = dict(scope, rootJobId=draft["rootJobId"],
               proposalId=patch["proposalId"], offline=True)
with Client(mcp=True) as c:
    fixed = completed(c, c.call("design_repair", request))
    for run in fixed.get("attempts", []):
        print(run["stage"], run["runId"], run["specId"], run["status"])
    if fixed.get("status") != "PASS":
        raise RuntimeError(fixed)
    changed = fixed["lastPatch"]["blueprint"]
    print(c.design_diff(built["blueprint"], changed, project=p))
    again = completed(c, c.sim_run(changed, project=p, spec_from_run=old["runId"],
                                    root_job_id=draft["rootJobId"], offline=True))
    print(again["runId"], again["specId"], again["status"])
```

这里 `attempts[0]` 是原机复现，`attempts[1]` 是新候选的完整复验。最后一次 `sim_run` 使用 `specFromRun` 做独立复测，预期 `specId` 与原机相同、`runId` 不同、两路均在 8gt 到达。只需重新判定已有观测时，使用 `report`，不要再提交新仿真。

## 直接提交已知改动

若已确定要改哪个参数，在取得 `old` 后可选用下面的流程。这里直接声明新旧值，预览结果的 `proposalId` 在顶层。先检查影响范围。

```python
edit = dict(project=p, blueprint=built["blueprint"], report=old["report"],
            base_revision=built["revision"], root_job_id=built["rootJobId"],
            changes=[{"path": "b.tail", "before": "3rt", "value": "2rt"}])
with Client(mcp=True) as c:
    plan = c.design_patch_preview(**edit)
    print(plan["status"], plan.get("physicalChanges"))
```

确认目标格和参数无误后再写出新候选，并按原运行的要求启动独立试验。

```python
if plan.get("status") != "PREVIEW" or not plan["applicable"]:
    raise RuntimeError(plan)
with Client(mcp=True) as c:
    patched = c.design_patch(**edit, proposal_id=plan["proposalId"])
    if patched.get("status") != "STATIC_OK":
        raise RuntimeError(patched)
    verified = completed(c, c.sim_run(patched["blueprint"], project=p,
                                     spec_from_run=old["runId"], offline=True,
                                     root_job_id=plan["rootJobId"]))
    print(verified["candidateId"], verified["specId"], verified["status"])
```

## 选择修订工具

| 需求 | MCP 工具 | 关键输入 |
|---|---|---|
| 自己给出字面量改动 | `design_patch_preview`、`design_patch` | `project`、`blueprint`、`baseRevision`、`changes`。提交时带上原预览的 `proposalId` 和 `rootJobId` |
| 从故障记录修复一个允许修改的参数 | `design_repair_preview`、`design_repair` | `project`、`report`，可选 `blueprint`、`role`、`actor`、`authorization`、`rootJobId` 和 `budget`。执行时带上预览的 `proposalId`，可传 `offline` |
| 调整指定连接 | `design_route_repair` | `project`、`blueprint`、`authorizedNetworks`，结合原报告或明确的测试和冻结规格定位问题 |
| 替换一个显式实现 | `design_impl_repair` | `project`、`blueprint`、`report`、`instance`、`baseRevision`。可用 `implementations` 缩小允许的实现集合 |

网络和实现修复均返回任务号，按上述 `completed` 流程读取结果。命令行、Java 和 Python 调用同一组操作，见[接口对照](tools.md)、[实现替换](../examples/implementation/README.md)与[码头信号](../examples/quay/README.md)。
