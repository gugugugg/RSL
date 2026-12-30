# 设计差异、重算与冻结试次

[汇总](./results.json)来自解包后的 k09 原包。两个小工程使用新的工程目录和原包编译器。WordStep 查询直接读取旧档。脚本只执行静态编译、规格冻结和只读查询。

## 如何看页

[单成员示例](./responses/single.json)的 `counts`、`first` 和 `firstOffset` 对应全部类别。沿用同一条请求的 `pageRef` 与 `limit`，将 `offset` 设为 `firstOffset.trial` 即可跳到[成员和试次](./responses/single-trials.json)。[中间页](./responses/next.json)与[末页](./responses/last.json)展示同一主集合中的其他行。更换[候选](./responses/stale-child.json)、[规格](./responses/stale-spec.json)、[角色](./responses/stale-role.json)、[页长](./responses/stale-limit.json)或[原件材料](./responses/changed-material.json)后，旧页失效。

- `POSTHOC` 由两份归档比较得出。直接变化包含归档输入、逻辑声明和中间表示。传递影响展示前后依赖图中的一条传播路径。分节实物比较把仅有字段来源不同的格位列为 `sourceOnly`。
- `BUILD_RECEIPT` 来自构建时记录。父子各自的 `workSnapshot` 给出已绑定的物理阶段账本和切片统计。只有 `recomputation.status=MATCHED` 才把重建与复用量归给所选父件。整机静态结果单列于 `wholeMachineRecheck`。[仅有蓝图的副本](./responses/missing.json)展示缺少依赖材料及整机回执时的可查范围。
- [无规格](./responses/design.json)时只查设计。选定规格后按新候选复核冻结合同。试次关联属于静态可能影响，实际覆盖另查明确选定的成员报告。

## 复核结果

[Relay.rsl](./Relay.rsl) 修改 `opened` 的逻辑并移除临时工作区的测试声明。原规格仍能区分[相同角色的两个成员](./responses/pair-trials.json)，每个成员都有 `case-1` 和 `case-2`。独立单成员中只建议给 `sim_batch` 传 `case-1`，纯等待的第二项列为未知。[无可选项](./responses/no-selection.json)时不生成批次。多角色规格[未选角色](./responses/role-required.json)会被拒绝，[选择 take](./responses/role-selected.json)后保留原成员序号，并指向按原组绑定的 `sim_run`。

[Isolation.rsl](./Isolation.rsl) 的三条线路互相隔离。每种修改都从同一父件重新编译。下表按回执计数。

| 变更 | 本次搜索 | 复用搜索 | 整机复查接收端 | 回退 |
| --- | ---: | ---: | ---: | --- |
| [保持原样](./responses/route-same.json) | 0 | 3 | 3 | 否 |
| [移动第一条线路的驱动](./responses/route-move.json) | 1 | 2 | 3 | 否 |
| [扩大整机边界](./responses/route-bounds.json) | 3 | 0 | 3 | 是 |

[移动前后的接面](./responses/route-endpoints.json)显示驱动横坐标从 2 变为 5，接收端位置保持不变，静态功率从 9 变为 12。复跑逐项对照编译回执中的驱动、接收端、原因及搜索记录。

[WordStep 故障版](./responses/word-change.json)在 `take` 声明处出现直接变化。1,546 个节中有 1,528 个节变化。[修复版相对正确基线](./responses/word-restored.json)复用 213,352 个格位。[改为相对故障版](./responses/word-other-parent.json)时，回执标为 `DIFFERENT_PARENT`，不把这笔复用记到故障版上。[修改冻结字表](./responses/word-fixed-parameter.json)会得到 `FIXED_PARAMETER`。

## 复跑

使用 Python 3、JDK 25 和解包目录 `KIT`。脚本会在新的 `WORK` 内创建工程、保存请求与响应，逐项核对 [SDK](./responses/single.json)、[MCP](./responses/mcp.json) 与 [CLI](./responses/cli.json) 的结果。可通过 `--java` 指定 Java 25 可执行文件。

```shell
python -X utf8 evidence/wide-v14/impact/replay.py KIT WORK
```

要复核 WordStep，可直接使用 [word.py](../word.py) 完成四次编译后的 `WORD_WORK`。若已有工程、候选和 `results.json`，只运行下面第二条。

```shell
python -X utf8 evidence/wide-v14/word.py KIT WORD_WORK --case base bad fixed image --phase compile --work-budget 1000000000
python -X utf8 evidence/wide-v14/impact/replay.py KIT NEW_WORK --word-work WORD_WORK
```
