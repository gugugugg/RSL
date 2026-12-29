# 7.09　16 路 Crossbar 的自动局部改线

本次通过 `RslApi.call("assistant_route_repair", request)` 运行。以 JDK 25.0.2 单独编译工作树中的 core、compiler、sim、tools，使用 `.lab/second release` 的离线引擎启动 Minecraft 26.4.1 Fabric GameTest 服务端。每次测量都新建隔离世界。两个故障从同一个重编译的父候选独立开始。验证范围为两处外部供电串扰。

| 场景 | 实测串扰源 → 首个上电粉格 | 首测失败数 | 改动格 | 从新基线复测失败数 | 累计工作量 |
|---|---|---:|---:|---:|---|
| array16 | (5,1,9) → (5,1,10)，X0 | 18 / 576 | 22 | 0 / 576 | 844 → 1420 → 1480 → 2056 |
| alternate16 | (5,1,21) → (5,1,22)，X4 | 18 / 576 | 22 | 0 / 576 | 844 → 1420 → 1482 → 2058 |

两次无干扰基线都通过。首次异常均发生在干扰场景全低向量的第 0 gt、post 阶段，首个异常粉格读数为 15。助手依据真实失败断言和触点反馈分类为 `EXTERNAL_CROSSTALK`。重布固定另外 15 路，保留手工段和机械预留，再从写出的子候选读回线路。复测包含无干扰和有干扰两组，每组全低、全高和 16 个单路高向量，逐一核对 16 路。每轮 36 个用例、576 gt、10,368 行波形。验收以原生运行的 `assertions.tsv` 及 `summary.json` 为准。

验证器逐字节核对 [第四阶段的线路和冻结规格](../../04/results/fixtures/) 与本次父子候选导出的 `blocks.tsv`、`ports.tsv`、`spec.json`、`sweep.tsv`、`interference.tsv` 和子候选的 `changes.tsv`。父候选的工程修订包含本次新增的编辑权限，运行号和候选号由本次调用生成。

## 权限与停止条件

工程 `rsl.toml` 的 `[edit]` 声明 `networks = "bus.X0,bus.X4"`。每次调用的 `authorizedNetworks` 只能选择一条已授权线路，且必须与本次测出的故障线一致。测试使用示例副本，写入范围为副本的 `out/assistant/route-repair/<task>/`，未调用建造接口。

- 工程未声明网络时，请求自行附上 `editableNetworks` 仍得到 `NOT_AUTHORIZED`。已声明的工程请求 X1 也被拒绝。过期基版返回 `STALE_REVISION`。三次请求均没有启动原生测量。
- 把 X0 任务的总工作量上限设为 2055，首次测量和局部改线完成后已用 1480，剩余 575，少于整套复测需要的 576。任务保留子候选与差异，返回 `BUDGET_EXHAUSTED`，只启动一次世界，未将子候选记为通过。

## 复跑与读回

在仓库根目录用 PowerShell 7、JDK 25 和已有本地游戏依赖执行下列命令。`-Release` 指向解包后的离线发行目录。脚本会在新的 `.lab/route-repair-*` 目录编译源码、准备工程副本，依次启动五次 GameTest，并输出新的证据目录。

```powershell
./scripts/verify_route_repair.ps1 -Release '.lab/second release' -JavaHome 'C:\Program Files\Eclipse Adoptium\jdk-25.0.2.10-hotspot'
```

[核查摘要](verification.json) 记录候选、诊断、运行号和工作账。[原始记录](runs.zip) 保留请求、异步 job 结果、父子蓝图、三份任务报告、导出的冻结规格及五个运行目录。原始请求和报告中的绝对路径指向当次沙盒，可从压缩包内 `crossbar/out/assistant/route-repair/` 按任务号和运行号定位。无权限样例归在 `undeclared/`。

接口必填 `project`、`blueprint`、`scene` 和单项数组 `authorizedNetworks`，可传 `baseRevision`、工程内的 `spec` 路径与 `budget`。先通过 `design_compile` 生成当前工程的父候选。异步调用返回 `jobId`，随后使用 `job_result` 读取 `result.status`、`result.stopReason` 和 `completed`。任务的外层 `SUCCEEDED` 表明接口完成，候选须由内层 `PASS` 确认通过。
