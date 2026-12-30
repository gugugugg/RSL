# W2 多接收端时钟与跨层总线

两个工程都把端点、姿态和安装边界固定。源码预先声明先最小化 `materials()`，相等时再最小化 `volume()`。每个候选的预算均为 500,000 个工作单位、80,000 次搜索展开。脚本还核对原硬条件、冻结的测试与激励、每个接收端的公开延迟、同一信号的支路偏斜及到达强度。

- [ClockTree.rsl](src/ClockTree.rsl) 将一条时钟接到三个分开的接收端。三个接收端各有独立的中继器与观测点。试验发出四个脉冲，分别核对上升和下降沿。
- [Bus.rsl](src/Bus.rsl) 的四位总线从上层平台降到已有的石质地板，跨越三格高度。依次送入单独置位的四种字、交错位型、全一和全零。

## 复现与回读

从仓库根目录运行。将 `REFERENCE` 和 `IMPROVED` 分别替换为参考工具包和改进工具包的解压目录，`WORK` 指向空工作目录。保留同级 [wires.py](../wires.py) 中的命令调用和原始事件读取函数。

```powershell
python -B -X utf8 evidence/wide-v14/routing/verify.py REFERENCE IMPROVED WORK --phase compile
python -B -X utf8 evidence/wide-v14/routing/verify.py REFERENCE IMPROVED WORK --phase audit
python -B -X utf8 evidence/wide-v14/routing/verify.py REFERENCE IMPROVED WORK --phase run
python -B -X utf8 evidence/wide-v14/routing/verify.py REFERENCE IMPROVED WORK --phase verify
```

`compile` 在独立工程中构建四份候选并比较静态数据。`audit` 从现存候选重新读取静态数据。只有 `run` 启动原版，串行执行。可用 `--case clock` 或 `--case bus` 选择一组，也可以在构建或运行时加 `--side reference` 或 `--side improved` 选择一份候选。`verify` 对照该组两份原生试验的安装和完整边界记录。重跑会保留前次运行，复读时按 `latest.json` 选取最近的试次。

## 阅读结果

每组的 `comparison.json` 列出物料明细、自动路径与固定内容各占多少格、包围盒及部署空间、支撑上方预留的净空、搜索工作量、耗时、强度和各端时延。体积取所有实际材料的最小轴对齐包围盒。部署空间单列，净空不计作新增用料。

每组的 `measured.json` 列出实际试次、每条公开路径的翻转记录、每次上升沿的发送和接收时刻、内部接收点高电平强度及相对公开时限的余量。最小余量相同的端点全部列出。脚本核对每 tick 的 pre/post 读数、安装方块、支撑与中继器朝向，并逐条比较两份候选的公开翻转时刻。

## W3 盲例的反例回读

沿用[原始工程](../blind/Bend.rsl)和[独立手算](../blind/baseline.md)。将 `JAVA_HOME` 指向 JDK 25，`KIT` 和 `WORK` 分别替换为解压后的工具包与新工作目录。下列命令只做静态编译与蓝图回读。

```powershell
python -B -X utf8 evidence/wide-v14/routing/counterexamples.py KIT WORK
python -B -X utf8 evidence/wide-v14/routing/counterexamples.py KIT WORK --native
```

第二条命令用同一工程的 `Crossing` 启动独立原版服务器，并从原始接点记录核对两条边。输入在 0、20gt 变化，输出在 8、28gt 变化，上升和下降各用 8gt。记录保存在 `crossing-*/wave.json`。

[复跑脚本](counterexamples.py)保存每次编译的源文件和命令，并写出 `WORK/result.json`。[AuditBend.java](AuditBend.java) 在自动线路上找一段两侧有余地的直线。每次从同一候选另取副本，只改方块，保留布局和连接声明，再用 `Layout.recheck` 重建网络。

|改动|k17 静态回读|通过的对照|
|---|---|---|
|移除中间一格粉|下游 9,4,-16 失去供电|原件 46 格|
|加一条旁线直至贴住原线|`WIRE_SHORT` 定位两线触点|旁线留一格空隙|
|贴放红石块|`WIRE_POWER` 指向红石块|红石块移远一格|
|外部中继器向相邻石块输出|`WIRE_POWER` 同时指出中继器和传电石块|移除石块，或反转中继器|
|活塞行程穿过线路|指出运动被阻挡的线格|活塞朝外|

把两处供电干扰直接加入源码后，两份工程均重新布通。干扰源或传电石块距最近的自动红石粉均为两格，候选分别为 47、50 格。以上结果和各项诊断见 [k17 记录](w3-k17.json)。

时限为 8gt 时盲例可行。改成 2gt 后返回 `NO_SOLUTION`。即使自动段双向零延迟、忽略衰减和方向，从起点到终点仍须经过合计 8gt 的固定中继器。含其他介质、机械运动或未证实条件时不使用这项证明。[W1](../wires/src/Crossing.rsl) 的 5gt 对照只找到估算 6gt 的路线，其中含自动中继器，仍为 `SEARCH_STALLED`。

另在工作目录分别把工程清单和锁文件的修订改成 draft.2、draft.3，以 k14 和 k17 各编译原件、两种供电干扰和 2gt 时限。六对可行结果逐格比较了方块、状态与归属，另核对端口和时延。各对一致，旧修订仍保留一格的相邻距离，2gt 时限的诊断也保持为 `SEARCH_STALLED`。
