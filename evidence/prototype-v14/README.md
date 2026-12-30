# RSL v1.4 原型复验

本目录保留用于复验的 RSL 工程、对照客户端和结果。机器、测试体、激励与期望全部在 RSL 中。Python 用来重复调用 RSL 工具并读取结果。运行机器不需要 Python 或模型服务。

## 先运行机器

使用带 `examples/logic-lab` 的原型包。以下命令假定从仓库根目录运行，PowerShell 7，JDK 25。原版试验需要本机可用的 Minecraft 26.4.1、Fabric 和 Loom 缓存。只做逻辑预演时不启动服务端。

```powershell
$kit = (Resolve-Path '.\dist\RSL-0.1.0-v1.4-prototype').Path
$p = Join-Path $kit 'examples/logic-lab'
$rsl = Join-Path $kit 'rsl.bat'
& $rsl logic-preview bench.word.Issue --project $p --json |
    ConvertFrom-Json | Select-Object kind,match,mismatch,unresolved
$b = & $rsl compile --project $p --test bench.bank.ReadWrite --json | ConvertFrom-Json
& $rsl test --project $p --blueprint $b.blueprint --spec-id $b.specId --root-job-id $b.rootJobId --json
```

重新从源码构建时，先在仓库根目录执行 `.\evidence\prototype-v14\Build-Prototype.ps1 -Archive -Destination .\dist\my-prototype`，再将 `$kit` 指向新目录。该步骤需要 Gradle 离线缓存，已有输出目录会保留。随包的 `README.md` 还有握手机与 MCP 用法。

## 复验三项风险

复验客户端使用 Python 3.12。计量客户端另用 `psutil` 读取整个进程峰值，并由 JDK 25 编译测时用的 `Measure.java`。所有写入都使用新目录。

```powershell
$lab = (Resolve-Path '.\evidence\prototype-v14').Path
$work = Join-Path (Get-Location) ('.lab\trial-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $work | Out-Null
python -X utf8 "$lab\preview.py" $kit "$work\preview"
python -X utf8 "$lab\words\replay.py" --rsl $rsl
python -X utf8 "$lab\worlds.py" $kit "$work\worlds"
python -X utf8 "$lab\replay.py" $kit "$work\worlds" "$work\replay.json"
python -X utf8 "$lab\incremental\verify.py" $kit "$work\route" --suite move --plain --native
python -X utf8 "$lab\incremental\series.py" $kit "$work\pairs"
```

- `preview.py` 将同一源文件分别交给 CLI 和 MCP，按 7 条一页回读。再试删掉长按保护、换程序、同步改期望和跨作业错页。16 位版本还会尝试物理编译，当前保留 `TIMING_UNSAT` 结果。
- `worlds.py` 默认执行 7 次独立原版试验。可在新目录使用 `--suite mailbox`、`--suite bank` 或 `--suite boundary`。故障、缩短激励与修复只在新工程中发生。原握手规格先冻结，再分别检验故障和修复。`FAIL` 和 `ERROR` 是反例的预期观测，脚本另核其差异和责任。
- `compare.py` 只接受单根单时钟、固定驱动及整端口瞬时等值检查。它核对设计、规格、每次驱动、端口和试次，在实到输入上分别执行候选模型和冻结模型。绑定不全时报告 `evidenceGap`。单个案例可运行 `python -X utf8 compare.py <preview.json> <原生运行目录> --out <对照文件>`。
- `replay.py` 以新进程从原报告复判，不启动新世界。另检查压缩归档是否包含原始观测。分流场景逐条检查内部事件相对公开序号、准备阶段偏移、原版时刻与文件顺序。
- `verify.py` 默认各生成一个父件、增量件与冷建件。`--suite move` 测单个独立支路，`--suite scaled --lanes 6` 增加独立支路和障碍，`--suite changes` 改接收者、删障碍、换场地。`--native` 用于 `move`，在测量后分别运行三份已登记候选。
- `series.py` 固定 6 轮交错顺序，每轮测小工程和有障碍的六支路工程，每个编译请求使用新 JVM。另测三种依赖变更和两组不插桩的对照。每轮保留输入、请求、父件、复用量、物化量、四级 IR 比对、各阶段和进程峰值。

## 回读独立证据包

解压 `RSL-v1.4-prototype-evidence.zip`，令 `$proof` 指向其中包含 `worlds` 的目录。提供的运行资料包含候选、规格、原始观测、压缩历史与报告。以下命令仅重判，不修改原目录中的机器。输出路径可以另选。

```powershell
python -X utf8 "$proof\replay.py" $kit "$proof\worlds" "$work\archived-replay.json"
$log = Get-Content "$proof\routes\native.json" -Raw | ConvertFrom-Json
foreach ($case in @($log.parent, $log.incremental, $log.cold)) {
    & $rsl test --report "$proof\routes\trials\$($case.runId)\report.json" --json
}
$pulse = Get-Content "$proof\results\width.json" -Raw | ConvertFrom-Json
& $rsl test --report "$proof\pulse\$($pulse.saved.runId)\report.json" --json
```

前 7 次的预期状态按顺序为 `PASS, FAIL, PASS, PASS, ERROR, PASS, FAIL`。后三份布线报告均为 `PASS`。短脉冲报告会返回 `ERROR / MIN_HIGH`，这是刻意缩短输入的结果，命令退出码为 2。可与[这四次的复验结果](results/replay-extra.json)核对。

## 证据字段

- [同源预演](results/preview.json) 中 `verdict` 在完整预演和逻辑分页里为空。汇总仅提取模型、修订、数量、差异和预算。
- [原版对照](results/native.json) 的 `receivedInputs` 取自实际端口。`observed` 是对应有效窗口的输出。铜灯状态由安装和正文起点两次读取，并以实录的亮灭变化重建。`referenceStop` 之后只保留可观测事实。
- [原版重判](results/replay.json) 的 `layout` 为编译估算，`electrical` 为实录校验。分层单根时钟电路的普通单试次自动分流。`observations.json` 和 `history.rsev` 的 `logicTrace.internal.payload` 都包含 Base64 编码的 gzip 逐行 JSON。每条位于 `publicSeq` 条公开事件之后。准备期的 `gt` 加上 `setupGtOffset` 才与公开时轴一致。主历史查询显式标明 `ports+storage` 范围。`RSL_LOGIC_TRACE=split` 可在同类单层实验中启用分流，`full` 保留逐事件端口快照，后者在大实例上会显著增加堆占用。
- [三台布线候选的实测](results/route-native.json) 给出逐边界相等数和各个实到信号。计时采用相同配置的独立批次，避免把原版启动计入编译。
