# C1 与 C2 · 修订选择和工程搬迁

[结果摘录](results.json)分阶段记录。第一轮直接使用 v1.3 的首个发行候选 `kit01`。第二轮在同一副本中优先加载修订、工程导出和历史读取的修正类。之后分别在 `kit02` 和 `kit03` 完整副本中通过 `rsl serve` 离线复核。原生记录来自 Minecraft 26.4.1。

另见 [D1–D3 与 Q2–Q3 的对象和覆盖复核](coverage/README.md)。`kit06` 完整副本使用两份不同语义修订的封存记录，逐页核对库存、状态、信号、场地及运输事件。

## C1　选用原修订和迁移副本

第一轮 36 项检查覆盖无锁旧工程、旧锁降级、依赖缺锁、新修订的清单与锁、嵌套作用域、异常后复用线程、冻结规格、增量候选和 IR 接续。旧工具 stage8 普通检查拒绝了新副本的锁。另将无依赖工程的模块、入口和布局改成陌生组合，保留用户函数 `portOffset`。预览列出该函数的源码位置，迁移后仍调用原函数。新旧候选、设计、规格和计划号分别核对。

在发行包副本根目录打开 PowerShell 7，用带依赖的旧工程复现迁移。

```powershell
$old = (Resolve-Path examples/twin).Path
$next = Join-Path $PWD 'work/twin-v3'
$v = 'rsl-1.0-draft.3'
$a = .\rsl.bat compile --project $old --test Timing --json | ConvertFrom-Json
.\rsl.bat api lock_preview --project $old --semanticRevision $v --json
.\rsl.bat api lock_update --project $old --semanticRevision $v --out $next --json
$b = .\rsl.bat compile --project $next --test Timing --json | ConvertFrom-Json
$a, $b | Select-Object semanticRevision, designId, candidateId, specId
.\rsl.bat compile --project $next --spec $a.spec --json
```

在空的外部元件库下，新副本仍能用随附的标准库编译。最后一条命令应报 `SEMANTIC_REVISION`。[泊位示例](../../../examples/berth/README.md)将距离下限从 4 改为 6，命令行分别得到 18 格和 22 格。默认版原生测试的 5 条断言通过，接收端在第 6gt 首次升高。

## C2　原组、原件和本地引用

三份 [stage8 旧包](../../phase8-v12/exchange/)的四个成员按原判复现，三项通过、一项失败。选中 `compound.rsproj` 的一个成员重新导出，导入新目录后登记了原组和两个成员。随后把默认入口改为 `field.delay.Store`，改名测试并修改共享中继器和期望值。按原成员查询仍得到 `Arrival` 和 `Quiescent`，两个计划号及原组判决不变。用变动后的工作区重新打包旧候选被拒绝。

在仓库根目录以 `$cli` 指向发行包中的 `rsl.bat`，使用新的输出目录。

```powershell
$dest = Join-Path $PWD '.lab/compat-import'
$archive = (Resolve-Path evidence/phase8-v12/exchange/compound.rsproj).Path
$saved = & $cli unpack $archive --out $dest --json | ConvertFrom-Json
$member = $saved.runs[1]
& $cli api spec_read --project $dest --specFromRun $member --blueprint $saved.candidateId --json
& $cli test --project $dest --report $saved.runs[0] --json
```

第二轮 14 项归档检查包括混修订、证据缺失、未知必需事件和跨工程旧引用。加入包中的旧任务文件、授权文件、索引和未选中运行没有进入新工程。缺原始观测时解释页保留 `history_show`，不返回原件引用。

### 接收工程后核准本机编辑范围

历史候选的 `editPolicy` 和 `revision` 用于解释原件。新包的项目清单省略 `[edit]`，解包旧工程时也会去掉该表。本机迁移副本保留当前已核准的范围。范围不同会改变工作区修订，导入结果在 `compatibility.missing.compile` 中标明 `LOCAL_EDIT_SCOPE_CHANGED`，读档和按原报告复判各自独立。

接收者可以按本机需要配置 `rsl.toml` 的 `[edit]`，重新构建候选。要继续修改示例中的原候选，先核对源码、锁和原授权，再明确授权 `parameters = "gate.width"`。可在上一步导入的独立示例目录复现。

```powershell
$request = Join-Path $dest 'preview.json'
@{
    project = $dest
    blueprint = $saved.candidateId
    spec = $saved.specId
    baseRevision = $saved.revision
    changes = @(@{ path = 'gate.width'; value = '3rt' })
} | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $request -Encoding utf8NoBOM
& $cli api design_patch_preview "@$request" --json
Add-Content -LiteralPath (Join-Path $dest 'rsl.toml') -Value @('', '[edit]', 'parameters = "gate.width"')
& $cli api design_patch_preview "@$request" --json
```

在 `kit02` 中，首个请求返回 `STALE_REVISION`。本机授权后，`gate.width` 仍来自上层参数 `span`，结果为 `PROPOSAL_ONLY`。未授权时重编可生成本机候选，旧范围中的改动被拒为 `OUT_OF_SCOPE`。授权后重编得到原修订号，重新导出、导入后再次需要本机授权。原蓝图字节不变，原组和两个成员均在新目录登记。

另用 `examples/twin` 中的字面量验证补丁。导入新工程后只授权 `b.tail`，相邻实例 `a.tail` 返回 `OUT_OF_SCOPE`。将 `b.tail` 从 `3rt` 改成 `2rt`，用同一新根任务的 `proposalId` 提交，生成新候选并沿用原规格。静态结果为 `STATIC_OK`，原生复验仍为 `PENDING`。

`examples/implementation` 的 `Timing` 和 `Isolation` 分别指定 `send`、`receive`，两个角色共用原候选。导入后 `spec_read` 返回的成员场景、绑定和规则都与冻结结果相同。把第二个角色写成 `other` 得到 `UNKNOWN_ROLE`。重编后实现授权为空。通过本机 `lock_update` 迁移该工程和 `examples/crossbar` 时，原实现与网络授权各自保留。

### 原生观测与事件

| 新修订原生成员 | 操作数 | 事件数 | 迁移后原判 |
| --- | ---: | ---: | --- |
| 物流 | 716 | 802 | PASS |
| 农场 | 330 | 467 | 纯测量 |

首包导出遗漏了派生报告的 `initialStateChanges`。补齐字段后逐个比较两组 JSON 对象和解压后的 `rsl.events/3`。报告、观测、启动与预留回执、执行信息和历史均一致，新工程可独立取得证据页。农场记录沿用原运行号。

`kit02` 重测上表原件并加入新版物流原件、旧修订的 `Reopen` 双试次和 `Truth` 四试次。五份记录的报告、观测、启动与预留回执、执行信息、计量和解压后的历史均与原件相等。新版物流包含 13 个容器实例、722 次操作和 808 个事件。两份多试次记录的 `sitesByTrial`、`isolation.receipts`、`execution.trials` 分别有 2 和 4 项，`worldsByTrial` 均按原件保留空对象。

### 快照失败与回退

从 `retake` 原生记录只选取一次 L2 回退，随包登记了父运行、L3 分歧和 L2 重跑。三个运行按原序复判为 `PASS`、`FAIL` 和 `PASS`。独立导出分歧记录被拒为 `DIAGNOSTIC_ONLY`。去掉本机快照路径后，报告内的分支、独立 `branch.json` 和压缩历史内的分支相等，回退报告中的相对链接能定位到失败原件。

`kit03` 在复判入口启用独立分支核对。保留三次运行各自的原始观测，在独立副本上做以下对照。

| 副本操作 | 结果 |
| --- | --- |
| 保留原恢复链，只改导入目录 | 原分歧仍为失败，回退可核为 L2 通过 |
| 仅把回退的 `branch.json` 中 `comparison` 改为 `DIVERGED` | 复判拒绝，`BRANCH_MISMATCH` |
| 模拟旧包省略分支文件，在 `bundle.json` 的 `omitted` 保留对应项 | 用压缩历史中的分支复判，L2 通过 |
| 在上述旧格式副本中只改 `history.rsev` 的 `branch.comparison` | 复判拒绝，`BRANCH_MISMATCH` |
| 只把回退记录中的 `snapshotAttempt.branch.at` 增加一刻 | 导出拒绝，`RESTORE_ATTEMPT_MISMATCH` |

同一进程也复核了具名角色、旧组重新授权、字面量补丁、两份多试次原件、新版物流原件和农场测量。

### 包管理脚本

另在隔离副本复用[第一阶段包管理脚本](../../phase1-v12/packages/replay.py)。原脚本在第 273 行按早期单规格读取，当前单项验收封装在组中。仅将该处改为从 `members[0].scenario` 取得依赖后，28 次正常操作及 19 次预期拒绝均符合原断言。
