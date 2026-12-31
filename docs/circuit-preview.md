# 电路预检

[双路延时线](../examples/twin/src/twin.rsl)要求两路在第 8 游戏刻同时亮起。用 `circuit-preview` 可以直接在编译好的蓝图上模拟这次测试，找出哪一路迟到。整个预检在本机运行，无需启动 Minecraft。

| 想知道什么 | 用哪一步 |
| --- | --- |
| 每个时钟沿，寄存器应该写入什么值？ | [逻辑预演](v14.md)直接读源码。 |
| 按蓝图接好线后，哪一刻能读到高电平？ | 电路预检模拟支持的方块，比较接点读数与冻结的要求。 |
| 机器在游戏里是否满足要求？ | [原版试验](engine.md)在独立世界运行，生成可复判的报告。 |

## 安装可选组件

在 Windows x64 上准备 JDK 25、PowerShell 7.2 或更新版本及 64 位 CPython 3.12。在 v1.5 工具包根目录运行下面的命令，把安装目录换成自己的绝对路径。使用源码时，先执行 `.\gradlew.bat :rsl-tools:installDist`。

```powershell
$env:RSL_CIRCUIT_HOME = 'F:\RSL\mc-tick'
pwsh -File scripts/circuit/Install-Circuit.ps1
```

脚本在独立的 Python 环境里安装 Nucleation 0.22.0，并检查 mc-tick 的版本和驱动读数。可用 `-Python` 指定 `python.exe` 的完整路径，用 `-WheelDirectory` 指向本地 wheel 目录做离线安装。

新开终端时重新设置 `RSL_CIRCUIT_HOME`，使用 MCP 时也要把它传给启动 RSL 的进程。若未设置该变量，工具会在 `RSL_HOME` 下的 `circuit` 目录查找组件。遇到 `CIRCUIT_BACKEND_MISSING` 时，核对安装目录并运行 `pwsh -File scripts/circuit/Test-Circuit.ps1`。

没有安装组件时，仍可编译、做逻辑预演、读取历史和运行已配置的原版引擎。此时预检会返回 `NOT_VERIFIED`，`firstUncovered` 指出缺少的能力，`nextAction` 给出可用的后续操作。工具不会自动启动游戏。

## 找到晚两刻的输出

先编译并冻结 `Timing`。把同一次编译返回的候选号和规格号交给预检。若编译和预检属于同一项工作，用 `--root-job-id` 沿用编译任务的剩余额度。

```powershell
$p = 'examples/twin'
$b = .\rsl.bat compile --project $p --test Timing --json | ConvertFrom-Json -AsHashtable
$r = .\rsl.bat circuit-preview --project $p --candidate-id $b.candidateId `
    --spec-id $b.specId --root-job-id $b.rootJobId --json | ConvertFrom-Json -AsHashtable
$r.complete
$r.firstMismatch.port
$r.firstMismatch.firstViolationGt
$r.firstMismatch.observedGt
$r.firstMismatch.evaluatedGt
$r.firstUncovered
```

原始示例中，`firstMismatch.port` 指向 `outB`。比较下面三个时间，就能区分信号迟到和测试读数的时刻。

| 时间 | 对照读数 |
| --- | --- |
| `firstViolationGt = 8` | 预期上升的这一刻，A 路已高，B 路仍低。 |
| `observedGt = 10` | 在本刻动作前的 `pre` 首次读到 B 路上升。 |
| `evaluatedGt = 12` | 测试等满 12 刻，在本刻动作后的 `post` 检查上升沿时间。 |

从 B 路末端的中继器查回源码，确认 `b.tail` 为 `3rt`。下面的补丁只把新候选的延时调到 `2rt`，保留原工程和原规格。

```powershell
.\rsl.bat locate $b.blueprint --instance b.path.bed --pos 2,1,0
$change = Join-Path (Split-Path $b.blueprint) 'change.json'
'[{"path":"b.tail","before":"3rt","value":"2rt"}]' | Set-Content $change -Encoding utf8NoBOM
$fixed = .\rsl.bat patch $b.blueprint --project $p --baseRevision $b.revision `
    --changes "@$change" --root-job-id $b.rootJobId --json | ConvertFrom-Json -AsHashtable
.\rsl.bat circuit-preview --project $p --candidate-id $fixed.candidateId `
    --spec-id $b.specId --root-job-id $b.rootJobId --json
```

修复后，两路都应在第 8 刻上升。原来的 7 项检查中有 1 项不符，修复后 7 项全部匹配，`firstMismatch` 为 `null`。此时 `firstUncovered` 仍可能显示 `NATIVE_OBLIGATION`。例如，方块能否得到支撑还要在世界中检查，这类要求单列在 `coverage.nativeOnly` 中。

## 读懂结果

- `complete` 只说明是否跑完日程。先查 `coverage` 和首个缺项 `firstUncovered`，再看首个差异 `firstMismatch`。没有采样和读到低电平是两种情况。
- `match` 和 `mismatch` 分别统计相符和不符的检查。`unresolved` 统计已到达却无法判断的检查，`unreached` 统计尚未执行的检查。若输入未生效，先核对驱动位置和读回值。
- `previewGt` 包括准备、正文和清理实际推进的游戏刻。同刻多次动作仍按原顺序执行。预检计入工作量，不占用原版试验的 `simulationTicks`。
- 预检的 `kind` 为 `circuit`，`verdict` 固定为 `null`。需要正式判定时，先[配置原版引擎](engine.md)，再单独执行下列命令。这里的 `--offline` 会启动本地测试世界。

```powershell
.\rsl.bat test --project $p --blueprint $fixed.blueprint --spec-id $b.specId --root-job-id $b.rootJobId --offline
```

## 从 Python 或 MCP 逐项查看

在工具包根目录设置 `$env:PYTHONPATH = (Resolve-Path 'sdk/python').Path`。Python SDK 默认使用本地服务，把 `Client()` 改成 `Client(mcp=True)` 即可通过 MCP 运行同一段代码。

```python
from time import sleep
from rsl import Client

p = "examples/twin"
with Client() as client:
    b = client.design_compile(project=p, test="Timing")
    job = client.circuit_preview(p, b["candidateId"], b["specId"],
                                 root_job_id=b["rootJobId"])
    key = job["jobId"]
    while not client.job_status(key, project=p)["done"]:
        sleep(0.1)

    query = dict(project=p, view="circuit", attempt=job["attempt"], limit=2)
    page = client.job_result(key, **query)
    print(page["complete"], page["match"], page["mismatch"])
    if page["firstMismatch"]:
        diff = page["firstMismatch"]
        print(diff["port"], diff["expectedGt"], diff["observedGt"])
    print(page["firstUncovered"])
    while True:
        for check in page["checks"]:
            print(check["checkIndex"], check["stage"], check["preview"])
        if page.get("next") is None:
            break
        page = client.job_result(key, **query, offset=page["next"], page_ref=page["pageRef"])
```

[MCP](mcp.md) 和 Java 调用 `circuit_preview` 时传 `project`、`candidateId`、`specId`，可选 `rootJobId` 和 `budget`。用 `job_status` 等待结束，再用 `job_result` 的 `view="circuit"` 读取同一次提交。续页时保留工程、`jobId`、`attempt`、视图和页长，传回上一页的 `pageRef`，以 `next` 作为 `offset`。关闭客户端后仍可用同一工程和提交编号重读。

## 哪些机器直接用原版

预检面向单分区、单角色、单次试验的确定性布尔电路。它按冻结的动作驱动接点，使用蓝图中的方块、朝向和接线。改过源码后需要重新编译才能检查新设计。候选号和规格号必须属于同一工程且相互兼容。

反馈会改变后续动作、依赖实体或物品流、涉及跨维度或快照恢复时，直接使用原版。活塞搬运、观察者、容器、模拟强度和内部事件顺序也应交给原版。

mc-tick 的安装范围上限为 8,000,000 格。计算范围时，驱动、接点、必要的邻格和中间空隙都算在内。像 [R16](../examples/r16/README.md) 这样超出范围的机器，可先编译一个带独立端口和测试的模块，单独检查它的接线。整机仍需用自己的测试验证。

每页按冻结测试的原始检查顺序切分。断言在 `checks` 中，纯测量记录在 `reports` 中，按两者的 `checkIndex` 可还原顺序。`returned` 和 `total` 包括两类行，断言计数只统计前者。
