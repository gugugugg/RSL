# RSL v1.4 复现材料

想运行语言，先看[使用指南](../../docs/v14.md)。想核实一条结论，从[开发与实测](../../RSL-v1.4-开发与实测.md)或下表进入。编号沿用[接口与验收](../../RSL-v1.4-接口与验收.md)。目录中的 k 编号标记本轮构建顺序，同一语义修订的旧结果保留原始编号。

| 任务 | 输入、操作和检查 | 已记录结果 |
| --- | --- | --- |
| H1、V1 小机与握手 | [原始工程](../prototype-v14/logic/src/WordStep.rsl)、[原版复验](word.py) | [七种情况](results/H1-V1.json)、[解压包三场](results/guide.json) |
| H2 字阵列 | [变体与交换](variants/README.md)、[启动和重开](startup.py) | [七个实机](results/H2.json)、[非法输入](results/H2-reject.json)、[启停](results/startup.json)、[连续脉冲](results/pulse.json)、[过热对照](burst/README.md) |
| H3、H4 处理器 | [源码、预演和逐沿读回](r16/README.md)、[独立换程序](blind/README.md) | [指令覆盖](results/H3.json)、[四场原版](results/H4.json)、[逐沿数据](results/r16/)、[换程序复用](results/grid-reuse.json) |
| V2、V3 证据范围 | [预演覆盖](coverage.py)、[实到事件与参考模型](comparison/README.md) | [中断和重读](results/V2.json)、[同工程六场](comparison/v3-readback.json) |
| I1 候选 | [切片](slices/)、[发布中止](publish/README.md) | [不同切法](results/I1.json)、[中止后重开](results/publication.txt) |
| I2、I3 局部修改 | [百万格](million/README.md)、[并列实例和共享支路](reuse/README.md) | [百万格输入](million/input.json)、[七组增量](results/I2-I3.json)、[输入接点实测](results/reuse/contacts.json) |
| I4 干扰 | [元件、诊断和整组](recheck/README.md) | [独立复判](recheck/verified.json) |
| W1–W3 物理布线 | [障碍与时序](wires/README.md)、[时钟和总线](routing/README.md)、[独立布局](blind/README.md) | [时序](results/W1.json)、[反例](results/W1-rejections.json)、[时钟](results/W2-clock.json)、[总线](results/W2-bus.json)、[实到记录](results/W3-contacts.json) |
| D1–D3 诊断 | [要求](diagnosis/README.md)、[来源](origin/README.md)、[影响](impact/README.md)、[物流](flow/README.md) | [旧档](diagnosis/results.json)、[定位](results/D2.json)、[改动](results/impact.json)、[物流](results/D3.json) |
| E1、E2 接入 | [修订对照](compat.py)、[独立试用与迁移](user/README.md) | [兼容](results/E1.json)、[新旧实测](results/migration.json)、[迁移比较](results/user/migration-review.json) |
| 计时 | [首次值错误](performance/README.md)、[局部修改和旧工程](performance/local/README.md) | [分组与原始行](results/performance/README.md) |

[后续复查](results/rerun/README.md)保留接点排序调整后的原版记录、批次与存储节复用、百万格和来源检查，以及父件并行预读前后的对照。

## 运行条件

脚本从仓库根目录执行，使用 PowerShell 7、JDK 25、Python 3.12。计量需要 `psutil`。`KIT` 指向解压后的发行目录，不用工作树中的开发类。每组实验使用独立 `WORK` 目录。原版阶段用 [26.4.1 引擎](../../docs/engine.md)，提前准备好引擎并设置 `RSL_ENGINE_HOME`。Python 只负责提交命令、改变输入和核查记录。

```powershell
$kit = (Resolve-Path 'dist/RSL-0.1.0-v1.4-preview.1').Path
$work = '.lab/repeat-wide'
python -B -X utf8 evidence/wide-v14/word.py $kit "$work/word" --case base --phase all --work-budget 20000000
python -B -X utf8 evidence/wide-v14/r16/verify.py $kit "$work/programs"
python -B -X utf8 evidence/wide-v14/reuse/contacts.py $kit "$work/contacts"
```

完整重跑需要为不同试次、世界、候选和原始观测分别预留存储。只想核对 6 条指令的样机，可按[档案复判步骤](../../docs/v14.md#直接重开-r16-实测档案)使用随版本单独提供的 `.rsproj`。`results` 里的结果摘要用于比较，无法替代原始观测。文中的 `work/`、`repository/` 和 `local/` 是路径的显示简写，执行时应使用实际目录或迁入后的运行编号。

独立材料包附有 `million-project`。将此目录的四份输入复制到 `.lab/wide14/million/project` 后可直接测量。有全仓库的用户也可以从 74 份原始源码重新准备。依赖旧试次、旧发行版、六台机器基准或仓库文档的脚本需要保留相应仓库路径，独立材料包不包含所有历史世界。
