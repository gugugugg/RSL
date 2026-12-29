# 替换 B 路的延时实现

[Pair](src/pair.rsl) 有两条独立线路。A 路始终使用 `Fast`，只有 B 路的实现选择可以改动。[清单](rsl.toml) 的 `[edit]` 限定了 `b.Fast,b.Slow`。`Timing` 要求两路均在第 8gt 上升，初始 B 路使用的 `Slow` 到第 10gt 才上升。`Isolation` 另外逐路驱动，检查未被激励的支路。

## 从发行包复验

先按[本地引擎说明](../../docs/engine.md)准备依赖。按[原规格复验](../../docs/review.md)依次编译 `Timing`、冻结 `Timing` 与 `Isolation` 两项要求、运行原机。然后用 `impl-repair` 只替换 B 路，核对新候选对原组的全部结果。通过外部工具执行时，按 [MCP 工作流](../../docs/mcp.md)读取任务结果与运行号。

## 在源码仓库复现

在包含 0.1.0 工具包、Java 25 和本地 Minecraft 26.4.1 引擎依赖的环境中，从工程仓库根目录运行以下命令。`-RslRoot` 可以指向另一个解包后的工具目录。

```powershell
./scripts/verify_implementation.ps1
./scripts/verify_implementation.ps1 -Screening
```

第一条命令用独立副本执行初始测试、权限和预算反例、失败重放及两项验收。第二条命令创建另一份测试夹具，在其基线建立前声明两个有权尝试的错误实现，分别验证时序与接口筛选。每轮产生独立的工作目录，原样例始终保留 `using Slow`。

## API

`design_impl_repair` 接受以下字段。MCP 使用表中字段名，Python 的 `client.design_impl_repair` 使用 `base_revision`、`root_job_id` 等下划线参数。

| 字段 | 内容 |
|---|---|
| `project` | 输入工程目录 |
| `blueprint` | 工程内的原始候选号或 `candidate.rsbp` 路径 |
| `report` | 工程内原始失败运行的编号、报告路径或运行目录，连同观测、规格及候选一起保留 |
| `instance` | 目标展开实例路径，本例为 `b` |
| `baseRevision` | 编译原始候选时返回的工程修订号 |
| `implementations` | 可选的进一步限制，例如 `["b.Fast"]`。省略时使用清单允许的其他实现 |
| `spec`、`specId`、`specFromRun` | 需要显式指定原规格时三选一，必须与归档规格一致 |
| `role` | 多角色验收中需要更换实现的角色 |
| `rootJobId` | 续用原任务时传入，保留已用工作量和余额 |
| `budget` | 共享工作量与分项额度，例如 `{"work": 120, "simulationTicks": 85}` |

修复器从原始观测重新判读失败，重新编译并定位唯一的显式 `using` 名称。新世界必须重放出同一故障。它仅在源码副本上替换这个名称，核对端口、占用、其他实例、环境及原测试定义，随后按原验收组复验。

返回的 `report` 包含每次尝试、实际运行、源码替换范围和方块级差异。通过时，`blueprint` 指向工具输出区中的新候选，`edits.json` 保存修改后的源码内容。输入工程和旧候选保留原状。

当前自动替换支持 `src/` 下单个展开实例对应的显式名称，以及明确归因到该实例输出的时序失败。重复展开的共享放置语句需要先拆分实例。直线中继链可在重放延迟一致时预估时序，其他可用实现仍要接受原生世界实测。
