# RSL 第二阶段复核指南

[查看波形和判据](复核浏览.html) · [机器可读汇总](verification.json) · [96 份报告索引](records/replay.json) · [调度时刻](records/inputs/timings.json) · [新旧交叉](records/shared/matrix.json)

离线浏览只需解压复核材料，打开 `复核浏览.html`。页面自带 19 条时序记录。保留同级 `records` 目录即可通过页面链接查看原始观测、判据和结果。复测时请另选输出目录，避免混淆不同批次的运行号。

## 不启动游戏，重判历史

在 Windows 上准备 JDK 25、Python 3.11 以上和 PowerShell 7.2 以上。把工具包解压为 `RSL-0.1.0-v1.2-stage2`，把复核材料解压为 `复核材料`，两者放在同一父目录。在父目录打开 PowerShell。也可以把下列两个变量改到源码工程的 `dist/RSL-0.1.0-v1.2-stage2` 与 `evidence/phase2-v12`。

```powershell
$kit = (Resolve-Path -LiteralPath "./RSL-0.1.0-v1.2-stage2").Path
$proof = (Resolve-Path -LiteralPath "./复核材料").Path
$out = Join-Path (Get-Location) ("review-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $out | Out-Null
python -B "$proof/replay.py" $kit "$out/replay"
python -B "$proof/verify_history.py" $kit "$proof/records/cross" "$out/history"
python -I "$proof/archive/replay.py" "$env:JAVA_HOME/bin/java.exe" "$kit/tools/lib/*" $out
```

1. `replay.py` 在空状态目录逐份读取蓝图、规格和观测，检查编号、结果、边沿、测量值和组成员归属。[75 次单次运行和 21 份组报告](records/replay.json)均复判一致。索引中的 `file` 相对于 `records`。原始响应里的绝对路径来自当时的机器。
2. `verify_history.py` 使用保存的两次真实复测，仅改工作副本。可检查重复样本、强制新跑、换规格、混组、改写编号、空角色绑定和缺端口。对照[拒绝结果](records/history/verification.json)。
3. [独立蓝图读取器](archive/README.md)运行 Java、Python 标准库解码、CLI、MCP 四项核对。结果见新建的 `r207-*` 子目录。G18 的库存移动字段应为 `fromSlot = 0`、`toSlot = 1`。

`JAVA_HOME` 应指向可运行 `java` 和 `javac` 的 JDK，两个程序需在当前终端的搜索路径中。安装和准备本机引擎的方法见解压工具包里的 `docs/engine.md`。

## 在新目录运行独立项目

沿用上面的变量。先做无需世界的检查。每个命令创建独立的输出目录。清单中的 `startup` 故意把引擎指向空目录，核对失败和重试均未扣除仿真时长。

```powershell
foreach ($suite in "ir", "reuse", "startup") {
    python -B -u "$proof/verify_stage2.py" $kit "$out/$suite" $suite
    if ($LASTEXITCODE -ne 0) { throw $suite }
}
python -B -u "$proof/verify_budget.py" $kit "$out/budget"
```

准备好本地 Minecraft、Fabric、GameTest 依赖后，再运行下列命令。`world` 从 `inputs` 已生成的两个隔离世界取副本。`package` 使用 `cross` 实际生成的记录。若这些目录已存在，先为本轮另设 `$out`。

```powershell
foreach ($suite in "inputs", "world", "cross", "package", "roles", "sources", "assistant") {
    python -B -u "$proof/verify_stage2.py" $kit "$out/$suite" $suite
    if ($LASTEXITCODE -ne 0) { throw $suite }
}
python -B -u "$proof/verify_shared.py" $kit "$out/shared"
```

| 项目 | 核对重点 | 本次记录 |
|---|---|---|
| ir | 结构、逻辑、布局、物理分开继续。改库存、私有上限、实例参数 | [续编](records/ir/resume.log) · [失效](records/ir/invalidation.json) |
| reuse | 七份档案、同一个样本重复提交、补丁保留整组 | [档案](records/reuse/profiles.json) · [跨规格拒绝](records/reuse/responses/patch-wrong.json) |
| startup、budget | 引擎未启动、首次展开耗尽、跨进程中断续办 | [重试](records/startup/jobs/twin1.json) · [中断](records/budget/detached.json) · [续办](records/budget/recovered.json) |
| inputs、world | 固定和反馈动作、同刻两次写入、初装、世界变更及缺失 | [输入](records/inputs/timings.json) · [场地缺项](records/world/responses/missing.json) |
| cross、package | 四端按原规格、旧运行或新修订执行整组，导出后换目录取回 | [13 组对照](records/cross/identity.json) · [独立工程包](records/package/shared.rsproj) |
| roles | 同一角色、分角色、全部、任一、嵌套组 | [五组对照](records/roles/roles.json) |
| sources | 实参位置、数组元素、非法档位、3gt 与 9gt 独立保留 | [末级来源](records/sources/responses/head-port.json) · [义务](records/sources/conditions.json) |
| assistant | 从单个失败成员找回整组，只改 `b.tail` 后复测 | [原始故障](records/assistant/start.json) · [复测](records/assistant/final-check.json) |
| shared | 生成和判据共用同一个函数，交叉验证旧机、新机 | [源码](projects/quay/src/pier.rsl) · [四次实测](records/shared/matrix.json) |

## 归档范围

- [第二阶段索引](verification.json)区分组与单次运行。每份完整的单次运行目录均含蓝图、场景、冻结规格、观测、报告和 GameTest 记录。历史重判使用原始记录。需重新执行时，从上列源项目重新生成，版本档案取自工具包。
- [工程包](records/package/shared.rsproj)封装一份实际候选、原组判据和一次整组运行。可按工具包内 `docs/packages.md` 导入。[空库导入](records/portable/comparison.json)另用预置的 `twin-pass.rsproj` 检查离线恢复、重编译及新世界时序。
- [施工桥](records/game/bridge.json)与[部署记录](records/game/deployment.json)来自服务端模拟玩家。客户端画面沿用早期演示，未列入本阶段复判统计。
- [义务展开](records/obligations/held.log)、[短路控制](records/obligations/short.log)、[兼容性反例](records/supplementary/checks.json)是开发过程的补充核查。[模拟模型与计费](records/supplementary/summary.json)使用本地模拟接口和构造用量。它们与原生世界报告分开保存。
- [源码改动清单](records/changes.json)以第一阶段源码快照为对照。源码包包含本阶段构建所需档案、预览与验证程序。工程根目录按 `README.md` 的构建步骤生成发行包。第一阶段历史重判另需原工程中的第一阶段复核材料。
