# D2　从逻辑声明回到蓝图

[本轮结果](./results.json)来自解包后的 k03a。脚本只读已经生成的 WordStep 候选，另在新目录编译两份小工程和刷铁机。所有坐标都在部署分区的机器坐标系中。

| 核对项 | 可回读证据 |
| --- | --- |
| 从 `pc[0]` 找到直接实现 | [声明与格位](./responses/word-pc.json)中的铜灯在 `(12,34,-2)`，使能比较器在 `(12,34,-8)`，读线示例在 `(16,43,96)`。[从铜灯反查](./responses/word-storage.json)首项为 `pc` 第 0 位 |
| 一个门服务多个状态 | [take](./responses/word-take.json) 的共享门在 `(137,49,138)`。[第 1 页](./responses/word-shared-0.json)到[第 5 页](./responses/word-shared-4.json)合计 83 条，含声明本身及 `pc` 两位、`acc` 十六位、`words` 四个字的全部六十四位。逐条核对了这六组状态各一位的下一值和禁止写入路径 |
| 生成下标、折叠与分层共享 | [同名选择](./responses/ambiguous.json)、[按引用选定一项](./responses/selected-one.json)、[折叠成零](./responses/folded.json)和[分层门的受益位](./responses/shared-cell.json)均来自 [Probe.rsl](./Probe.rsl) |
| 修改与实例隔离 | [Variant.rsl](./Variant.rsl) 分别换序传参、平移两行、改名，再读旧候选。旧声明引用与旧页会被拒绝。[旋转加镜像的实例](./responses/edits-pose.json)反查只得到该实例的声明 |
| 旧蓝图 | [3 列 2 行的刷铁机](./responses/legacy-iron-physical.json)在 `(72,0,42)` 定位到 `cells[5].furnace`。[U4 P0017](./responses/legacy-u4-logic.json)在 `(210,57,30)` 保留中继器来源，逻辑来源为 `NOT_RECORDED` |

`physicalCells` 统计所选逻辑位涉及的不同格位。`total` 统计逐位关系，包含共同依赖和无独立格位的名称。`direct` 表示格位所在的节点就是所列逻辑位的节点。`firstByPhysical` 按实物类别优先展示直接格位，`firstByRole` 按作用给出样本。`usedBy` 中的 `examplePath` 是当前候选内部的一条逻辑门路径，节点编号只在该候选的相应实例中有效。

## 复跑

使用 Python 3 和 JDK 25。先用 [word.py](../word.py) 在同一个工程副本中完成基线编译。若已有该脚本生成的 `WORD_WORK/results.json`、工程和候选，可以直接运行第二条命令。

```shell
python -X utf8 evidence/wide-v14/word.py KIT WORD_WORK --case base --phase compile --work-budget 1000000000
python -X utf8 evidence/wide-v14/origin/replay.py KIT NEW_WORK WORD_WORK
```

`KIT` 指向解包目录，`NEW_WORK` 用新目录。可用 `--java` 指定 Java 25 可执行文件，用 `--machines` 指定仓库里的 `六台机器`。脚本在 `NEW_WORK/results.json` 写入汇总，在 `NEW_WORK/responses/` 保存查询原件，并核对 [SDK](./responses/word-pc.json)、[MCP](./responses/word-mcp.json) 与 [CLI](./responses/word-cli.json) 的同页结果。复跑使用新返回的候选号、声明引用和页引用。
