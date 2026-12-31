# RSL 0.1.0 工具与 SDK

[字表、逐沿预演和 16 位处理器](v14.md)介绍 `logic-preview`、`locate --view logic`、`diagnose --section comparison` 以及相应的 MCP 操作。

[MCP 工作流](mcp.md)从外部客户端连接工具包，按一次原生故障完成定位、预览和复验。[复核原组](review.md)介绍按旧规格换机复测、单独列出附加反例和拒绝跨批拼接。[同组复测示例](stage2.md)包含四级 IR、分节读取、兼容性、现场档案、来源和预算的操作示例。

以下命令在发行包根目录的 PowerShell 7.2 或更新版本中运行。保留 `rsl.bat`、`tools/lib`、`scripts`、`mods`、`library` 的相对位置。工具使用 Java 25。若本机安装了多个版本，请把 `JAVA_HOME` 指向 JDK 25 根目录。Python 部分另需 Python 3.10 或更新版本，只用标准库。

## 先编译，再定位一个真实的时序问题

[双路延时线](../examples/twin/src/twin.rsl)故意让第二路多延迟一个红石刻。静态检查、编译、字面量补丁、已有记录查询和格式转换都可在没有游戏服务端的机器上完成。新试验与自动修复中的复现、复验需要本机原生引擎。

```powershell
.\rsl.bat help
$project = 'examples/twin'
$dir = Join-Path $PWD ('out/' + [guid]::NewGuid().ToString('N'))
.\rsl.bat inspect --project $project --json
.\rsl.bat check --project $project
$c = .\rsl.bat compile --project $project --test Timing --out "$dir/baseline" --json | ConvertFrom-Json
$c | Select-Object status, entry, cells, revision, candidateId, specId, blueprint, spec
.\rsl.bat query $c.blueprint
.\rsl.bat locate $c.blueprint --instance b.path.bed --pos 2,1,0 --json
```

`inspect` 列出入口、测试和可编辑参数。`check` 静态展开入口。`compile` 写出蓝图，指定 `--test Timing` 后同时冻结测试。这里应看到 `demo.twin.TwinDelay`、16 格、`STATIC_OK`。`locate` 将实例局部格 `(2,1,0)` 映射为机器格 `(2,1,2)`，`sources.delay.path` 指向 `b.tail`。省略 `--instance` 时直接传 `--pos 2,1,2`。跨分区查格可加 `--partId`，从端口查起用 `--port outB`。

### 可选的电路预检

安装[本机预检组件](circuit-preview.md)后，可以先模拟刚编译的电路。用 `firstMismatch` 查看首个差异，用 `firstUncovered` 查看未覆盖的要求。预检没有原版判定。

```powershell
.\rsl.bat circuit-preview --project $project --candidate-id $c.candidateId --spec-id $c.specId --root-job-id $c.rootJobId --json
```

### 运行一次原生测试

新仿真需要本机已有 Minecraft Java 26.4.1 服务端和对应的 Fabric 运行依赖。按[离线引擎说明](engine.md)准备本机文件。检查脚本优先使用 `RSL_ENGINE_HOME`，未设置时读取 `GRADLE_USER_HOME` 下的缓存或 `$HOME/.gradle`。

```powershell
pwsh -NoProfile -File .\scripts\Prepare-Engine.ps1
```

检查通过后运行下一段。`--offline` 表示离线启动本地服务端，仍然会创建并运行测试世界。只想查看已有观测时，跳到下一节。

```powershell
$run = .\rsl.bat test --project $project --blueprint $c.blueprint --spec $c.spec --offline --results "$dir/runs" --json | ConvertFrom-Json
$testExit = $LASTEXITCODE
$run | Select-Object status, runId, report, blueprint, diagnostics
```

本例应得到 `FAIL` 和退出码 1。`outA` 在 8gt 到达，`outB` 的 `TIMING_LATE` 显示期望 8gt、实测 10gt。若出现 `ERROR`，先读消息和本轮 `server.log`，不要把服务端启动问题当成电路失败。

### 查看轨迹和离线复判

新测试返回的 `$run.report` 是 `report.json` 的路径。已有归档时，把下面第一段的变量设为该次运行的目录，不需要先编译。发行包的预览记录放在蓝图旁边，以 `.rsbp.files` 结尾。没有归档且刚完成上一步时，直接执行第二段。

```powershell
$archive = Read-Host '输入包含 report.json 的运行目录'
$file = if ($archive.EndsWith('.rsbp.files')) { $archive.Substring(0, $archive.Length - 6) } else { Join-Path $archive 'candidate.rsbp' }
$run = [pscustomobject]@{
    blueprint = $file
    report = Join-Path $archive 'report.json'
}
```

```powershell
.\rsl.bat query $run.blueprint --report $run.report --port outB
.\rsl.bat trace $run.report --port outB --from 8gt --to 10gt --json
.\rsl.bat test --blueprint $run.blueprint --report $run.report
```

`query` 读取判定和诊断，`trace` 读取原始采样。这里 8gt、9gt 的 `pre` 和 `post` 都为 0，10gt 的两次采样均为 15。`test --report` 用同一轮的[原始观测](history.md#保留哪些文件)和冻结计划重新判定，不启动世界。应保留整轮目录，不能把其他候选的报告与本轮蓝图混用。查询失败报告也会返回退出码 1。

`trace` 的时间区间包含两端。多组试验可用 `--trial` 选择，长轨迹用 `--limit 100 --offset 0` 分页。响应若有 `next`，将它作为下次 `--offset`。自定义过 `--results` 时，直接传报告文件路径最方便。

### 修订第二路，保持原测试

以下命令使用第一节编译得到的 `$c`、`$project` 和 `$dir`。工程的 `rsl.toml` 在 `[edit]` 中允许修改 `b.tail`。用 UTF-8 文件传递 JSON，避免终端把双引号当作命令参数的一部分处理。

```powershell
$changes = Join-Path $dir 'changes.json'
'[{"path":"b.tail","before":"3rt","value":"2rt"}]' | Set-Content -LiteralPath $changes -Encoding utf8NoBOM
$patched = .\rsl.bat patch $c.blueprint --project $project --baseRevision $c.revision --changes "@$changes" --out "$dir/repaired" --json | ConvertFrom-Json
$patched | Select-Object status, verification, candidateId, specId, blueprint
$patched.specId -eq $c.specId
.\rsl.bat diff $c.blueprint $patched.blueprint --json
```

应看到 `specId` 一致，只有 `main` 分区 `(2,1,2)` 的中继器 `delay` 从 3 变成 2。修订文件保存在新候选目录，原工程源码保持原样。`STALE_REVISION` 表示工程、父候选或原值已经变化，请重新检查现有内容。`OUT_OF_SCOPE` 表示参数不在工程允许修改的范围内。

`verification = PENDING` 表示新候选仍待实测。有原生运行环境时，传入原来的 `$c.spec` 再跑一次，检查新报告中两路是否均在 8gt 到达。

```powershell
.\rsl.bat test --project $project --blueprint $patched.blueprint --spec $c.spec --offline --results "$dir/runs"
```

## 读懂文件与退出码

| 输出 | 含义 |
|---|---|
| `compile.json`、`candidate.rsbp`、`ir/` | 编译摘要、可读取的蓝图、中间结果。`revision` 标识工程修订，`candidateId` 区分候选 |
| `profile.json`、`scenario.json`、`acceptance.json` | 目标档案、当前成员计划和带来源修订的完整验收组。比较报告时核对 `profileId` 与 `specId` |
| `history.rsev`、`report.json`、`server.log` | 新封存的原始观测、判定结果和服务端日志。旧记录可从 `observations.json` 读取实际观测。每次新运行有自己的 `runId` |

省略 `--out` 时，编译写到工程的 `out/candidates/<候选号>/`。若指定 `--out x.rsbp`，配套文件会放在 `x.rsbp.files/`。候选已存在时换一个输出路径。省略 `--results` 时，指定了工程的新运行默认写到工程内的 `out/runs/`。

| 退出码 | 如何处理 |
|---|---|
| 0 | 读取成功、静态编译成功或判定通过等。要确认通过测试，还要看 `status` 是否为 `PASS` |
| 1 | `FAIL`，检查失败断言或诊断 |
| 2 | `ERROR`、`BUDGET_EXHAUSTED` 或 `CANCELLED`，检查错误与已完成的部分 |
| 3 | `INCONCLUSIVE` 或 `NOT_VERIFIED` 表示证据不足。`RECOMPILE_REQUIRED` 表示档案变化影响已用内容。`HISTORICAL` 表示只能查旧记录 |

## 编译参数、元件库和交换

用 `inspect` 取回当前 `revision` 和 `profileId`。检查、编译和优化时可同时传 `--revision` 与 `--profile-id` 锁定这两个值。Python 参数对应 `revision` 和 `profile_id`，MCP 与 Java 对应 `revision` 和 `profileId`。目标档案由工程的 `[target].profile` 选择。修订过期会得到 `STALE_REVISION`，档案不符会得到 `PROFILE_MISMATCH`。

`--project` 指定含 `rsl.toml` 的工程，`--json` 输出便于程序读取的 JSON。`check` 可接源文件路径，`compile` 可接入口名，省略入口时使用工程默认值，带 `--test` 时可由测试确定被测对象。`--parameters` 提供目标参数，`--testParameters` 提供测试参数。两者接 JSON 对象或 `@文件`，时间写成 `"2rt"` 一类字符串。`check --ast` 附上带源位置的语法树。新建验收时使用限定测试名或 `--group "@组文件"`，配合 `--revision` 锁定修订。复测时使用 `--spec` 规格号或文件，也可用 `--spec-from-run` 指定原运行号。选用其中一种。仅查看报告用 `--report`。旧档标为 `HISTORICAL` 时查 `historicalStatus`。完整操作见[同组复测](stage2.md)。

```powershell
.\rsl.bat search 延迟 --project $project --maxDelayGt 8 --json
.\rsl.bat compare Lane Track --project $project --json
.\rsl.bat api lock_preview --project $project --json
```

搜索还支持 `--kind`、`--tier`、`--shape`、`--maxWidth`、`--maxHeight`、`--maxDepth`、`--maxVolume`。`--version` 过滤游戏版本，`--packageVersion` 和 `--interfaceVersion` 过滤包与接口版本。`--conditions`、`--interfaces`、`--tags` 接 JSON 数组。显式加 `--includeCandidates` 才包含候选。核对依赖变化后，`api lock_update --project $project` 会写入新锁。

若已完成[语言教程](language.md)的 `work/bank`，可比较两种路数。这里沿用本页首节创建的 `$dir`。

```powershell
$variants = Join-Path $dir 'variants.json'
'[{"lanes":2},{"lanes":4}]' | Set-Content -LiteralPath $variants -Encoding utf8NoBOM
.\rsl.bat optimize --project work/bank --variants "@$variants" --json
```

`optimize` 展开参数组合并保存候选，默认按 `blocks`、`volume` 排序。这里两路和四路分别为 16 与 32 格。可用 `--objectives` 传目标名数组，用 `--budget` 传工作预算对象。`selected` 只表示静态排名选出的候选。

以下命令使用最初的双路工程。`pack` 保留工程和依赖，`unpack` 需要新的目标目录。与其他工具交换方块结构时用 `export` 和 `import`，留意 `.exchange.json` 记录的转换损失。导回的结构要重新确认端口、逻辑、测试与可施工性，详见[工程和离线交换](packages.md)。

```powershell
.\rsl.bat pack "$dir/twin.rsproj" --project $project --blueprint $c.blueprint --spec $c.spec
.\rsl.bat unpack "$dir/twin.rsproj" --out "$dir/restored"
.\rsl.bat export $c.blueprint --out "$dir/twin.nbt"
.\rsl.bat export $c.blueprint --out "$dir/twin.litematic"
.\rsl.bat import "$dir/twin.nbt" --project $project --out "$dir/imported.rsbp"
```

## Python SDK

在首节的 PowerShell 窗口中设置模块路径。以下脚本沿用 `$run` 中的双路蓝图和报告，先通过 `serve` 查询，再启动独立 MCP 进程核对判定。

```powershell
$env:PYTHONPATH = (Resolve-Path 'sdk/python').Path
@'
import sys
from rsl import Client

bp, report = sys.argv[1:]
with Client() as client:
    project = client.project_inspect("examples/twin")
    print(project["entry"], project["editableParameters"])
    query = client.design_query(bp, report=report, port="outB")
    print(query["candidateId"], query["status"])
    source = client.source_locate(bp, instance="b.path.bed", pos=[2, 1, 0])
    print(source["sources"]["delay"]["path"])
    trace = client.trace_read(report, port="outB", start=8, end=10)
    for sample in trace["samples"]:
        print(sample["gt"], sample["phase"], sample["value"])
    print(client.sim_run(bp, report=report)["status"])

with Client(mcp=True) as client:
    print([tool["name"] for tool in client.tools()])
    print(client.design_query(bp, report=report, port="outB")["status"])
'@ | python - $run.blueprint $run.report
```

`Client()` 会启动本地子进程，离开 `with` 时关闭。可把 `RSL_BIN` 设为需要使用的 `rsl.bat` 绝对路径。传输或工具调用异常可捕获 `rsl.RslError` 并读取 `error` 属性。正常收到的 `FAIL` 是判定结果。传入 `journal` 路径后会把完整请求与响应写入 JSONL，包括参数、文件路径和返回内容。

### 常用调用

| 目的 | Python 方法与参数 |
|---|---|
| 工程与元件 | `project_inspect(project)`、`design_check(project=...)`、`library_search("延迟", project=..., max_delay_gt=8)`、`library_compare(["Lane", "Track"], project=...)` |
| 创建候选 | `design_compile(project=..., entry=..., parameters=..., test=..., out=...)`，从结果取 `blueprint` 和 `spec` |
| 修订与保存 | `design_patch(base_revision, changes, blueprint=..., project=..., spec=...)`。`candidate_save(blueprint, project=..., report=..., name=..., version=...)` 将候选写入库 |
| 仿真 | `sim_run(blueprint, project=..., spec=..., offline=True)` 新建运行。传 `report=...` 改为同步复判 |
| 批次与分支 | `sim_batch(blueprint, project=..., cases=...)` 分批执行。`sim_branch(run_id, at, inputs, project=..., trial=...)` 从指定游戏刻开始改变输入。`inputs` 是含 `port`、`gt`、`value` 的对象列表 |
| 检查结果 | `design_query`、`source_locate`、`trace_read` 见上面的脚本。轨迹分页用 `offset`、`limit`，分区用 `part_id` 定位 |

表中 `...` 是待填的参数。Python 方法使用下划线命名，`client.call("操作名", 参数字典)` 使用协议字段名，例如 `baseRevision`、`partId`、`jobId`。命令行的 `--from`、`--to` 对应 `trace_read` 的 `start`、`end`，单位均为游戏刻。

### 等待长任务

CLI 的单次调用会等待结束。使用 SDK、MCP 或 Java 的 `call` 时，`design_optimize`、新仿真的 `sim_run`、`sim_batch`、`sim_branch`、`history_restore`、`design_repair`、`design_route_repair` 和 `design_impl_repair` 返回 `jobId`。只要能访问同一账本，换客户端或进程也能读取进度和结果。以下 Python 代码使用语言教程的工程，可在发行包根目录运行。

```python
from time import sleep
from rsl import Client

with Client() as client:
    job = client.design_optimize(project="work/bank", variants=[{"lanes": 2}, {"lanes": 4}])
    job_id = job["jobId"]
    cursor = 0
    while True:
        page = client.job_events(job_id, after=cursor)
        cursor = page["next"]
        if page["done"]:
            break
        sleep(0.2)
    result = client.job_result(job_id)
    if "result" in result:
        for row in result["result"]["ranking"]:
            print(row["parameters"], row["metrics"])
    else:
        print(result["status"], result.get("error"))
```

`job_status` 查看状态。`job_events` 用上次返回的 `next` 增量取事件。`job_pause`、`job_resume`、`job_cancel` 管理任务，暂停和取消在可中断的位置生效。`job_result` 的 `completed` 保存已完成子项。即使任务状态为 `SUCCEEDED`，还要检查 `result` 中的实际判定。 使用 `--root-job-id` 或 `root_job_id` 提交续办操作时，沿用已经支出的额度与原限额。

## Java、MCP 和原始协议

[Java 示例](../scripts/ReadCandidate.java)使用 `dev.rsl.tools.RslApi.call(String, JsonObject)`。下面两条命令专用于双路样例，分别用 Java 和 Python 读取同一轮结果。Java 运行命令要求 `JAVA_HOME` 指向 JDK 25。核对脚本会在输出目录写入两份结果及通信日志。

```powershell
& "$env:JAVA_HOME\bin\java.exe" -cp "tools/lib/*" scripts/ReadCandidate.java (Split-Path -Parent $run.report) "$dir/java.json" $run.blueprint
python sdk/python/verify_a02.py --blueprint $run.blueprint --report $run.report --out "$dir/clients"
```

- `.\rsl.bat api <操作名> "@参数文件" --json` 单次调用。文件内容是参数对象。`api` 也可使用单独的 `--project` 等命令行选项。
- `.\rsl.bat serve` 在标准输入输出上逐行传 UTF-8 JSON。请求使用 `schema`、`id`、`op`、`args`。响应带相同的 `id`，按 `ok` 读取 `result` 或 `error`。
- `.\rsl.bat mcp` 启动标准输入输出 MCP 服务。客户端配置中把启动程序指向解压目录里的 `rsl.bat`，参数为 `mcp`，工作目录为发行包根目录。可用 `initialize`、`notifications/initialized` 完成初始化，再用 `tools/list` 查看该包提供的工具和参数模式，用 `tools/call` 调用。关闭标准输入即可退出。

下面是直接发给 `serve` 的一整行输入。

```json
{"schema":1,"id":1,"op":"project_inspect","args":{"project":"examples/twin"}}
```

## 从原始故障定位到复验

命令行用具名选项。MCP 的 `tools/call` 和 Java 的 `RslApi.call` 传同名操作和参数对象。Python SDK 可用同名方法或 `Client.call`。传字典时保留表中字段的大小写。

| CLI | 工具名 | 输入与输出 |
|---|---|---|
| `diagnose` | `design_diagnose` | 传 `project`、`report`，按需指定 `blueprint` 或 `role`。读取诊断和可定位的来源、轨迹 |
| `repair-preview` | `design_repair_preview` | 在上述输入上可指定 `actor`、`authorization`、`rootJobId` 和 `budget`。读取 `lastPreview`，核对影响的源参数与实际方块 |
| `repair` | `design_repair` | 保持上一步的授权，带上预览签发的 `proposalId` 和根任务号，可传 `offline`。原机复现与新机复验分列于 `attempts` |
| `route-repair` | `design_route_repair` | 指定 `project`、`blueprint` 和 `authorizedNetworks`，用报告或选定规格追到可改的连接，复查实际重布、未授权网络与原判据 |
| `impl-repair` | `design_impl_repair` | 指定 `project`、`blueprint`、`report`、`instance` 和 `baseRevision`。可用 `implementations` 缩小允许的实现范围 |

下面使用第一节实际运行得到的 `$project`、`$c` 和 `$run`。原机晚 2gt，应先确认预览仅把 `b.tail` 从 `3rt` 调至 `2rt`。

```powershell
.\rsl.bat diagnose --project $project --report $run.report --blueprint $c.blueprint --json
$draft = .\rsl.bat repair-preview --project $project --report $run.report --blueprint $c.blueprint --json | ConvertFrom-Json
$draft.lastPreview | Select-Object applicable, proposalId, changes, physicalChanges
```

检查通过后在同一窗口执行。命令行等待复验结束。若未复现故障或没有可用方案，检查 `stopReason`，保留原报告。

```powershell
if ($draft.status -ne 'PREVIEW' -or -not $draft.lastPreview.applicable) { throw '请先核对预览结果' }
$fixed = .\rsl.bat repair --project $project --report $run.report --blueprint $c.blueprint --root-job-id $draft.rootJobId --proposal-id $draft.lastPreview.proposalId --offline --json | ConvertFrom-Json
$fixed.attempts | Select-Object stage, candidateId, specId, runId, status
```

直接给出改动时可用 `patch-preview` 和 `patch`。按故障定位修复的完整 MCP 代码见 [MCP 工作流](mcp.md)。另见[替换实现](review.md)和[码头信号](../examples/quay/README.md)。

## 调试与施工
- 新仿真可向 `sim_run` 传 `debug={"speed": 1, "breakpoints": [{"port": "outB", "kind": "power"}]}`。断点命中后会在本刻采样完成时暂停，运行目录的 `live.json` 记录停点。无人控制继续执行时请省略断点。
- `projection_preview`、`build_plan`、`build_status`、`build_apply`、`build_resume` 需要游戏端已授权的本机 `grantFile`，Python 参数为 `session_id`。执行和恢复还要传放置号与计划修订号，会实际改变游戏世界。先阅读[投影与施工说明](build.md)。


## 直接复核和扩展查询

- `review` 对应 `acceptance_review`。给出选定实物、原规格号和原始运行列表。旧候选与补充诊断单列，查看完整的[复核流程](review.md)。
- `space_resolve` 做源格、实例、机器与世界坐标之间的换算。`installation_read` 返回机器和测试夹具各自的放置记录。世界位置以实际挂载、锚点和分区为准。
- `history_show`、`history_compare`、`history_restore` 分别用于历史查询、对比与新运行恢复。先看[覆盖范围和缺项](history.md)再决定能否对恢复结果作判断。
- `farm_statistics` 和 `logistics_review` 的输入和统计口径见[农场与物流](farm.md)。`deployment_view` 可以从停服存档副本读取已建成的结构，按绑定位置重新试验。
- 用 `library_search` 按名称、标签和接口检索，再用 `library_compare` 对照尺寸和约束。默认只查正式元件，传 `includeCandidates=true` 可一并查看候选。见[元件和交换](packages.md)。
