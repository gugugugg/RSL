# W1　两束三位信号越过玻璃墙

[Crossing.rsl](src/Crossing.rsl) 把两个发送端、两个接收端和一条独立的干扰线固定在 27 × 6 × 29 格的场地里。源端和接收端都旋转了 90°，其中三个端点还做了 Z 轴镜像。发送端把 `Signal<Bits<3>>` 接到倒序排列的 `Bus<3>`。西侧显式逆序连接，抵消引脚倒序。东侧按原通道顺序连接，接收字相对于输入字倒序。例如输入 001，西侧收到 001，东侧收到 100。

玻璃墙覆盖 Z=13 处的全部宽度，墙顶在 Y=1。每路自动红石线要带着自己的支撑升到 Y=3 或更高。西侧第 2 位还经过 X=12 的相邻线路旁边。第一拍仅驱动这条邻线，之后交替驱动邻线与两个字，最后全部归零。发送端给西侧第 2 位多加 1rt 延迟，用来区分最慢接收位和其他位。

## 从交付包运行

在仓库根目录运行。将 `$kit` 改成要检验的解压包，将 `$work` 设为新的目录。脚本复制本工程与包内的 `examples/twin/profiles/lab-fabric.json`，顺序运行 CLI。只有 `run` 需要原版运行环境。

```powershell
$kit = '.lab/wide14/k03a'
$work = '.lab/wide14/wires/new-run'
$script = 'evidence/wide-v14/wires.py'
python -B -X utf8 $script $kit $work --phase compile
python -B -X utf8 $script $kit $work --phase run
python -B -X utf8 $script $kit $work --phase verify
```

要只读复核，加 `--phase verify --read-only`。要单独运行某一例，在 `run` 或 `verify` 后加 `--case strict` 等参数。每次运行保留单独的 `run-编号` 目录和原版原始记录，复核读取每例的 `latest.json`。

| 用例 | 相对原工程的变动 | 核查目标 |
| --- | --- | --- |
| edge | 无 | 西侧第 2 位允许 6gt，其余位允许 4gt。逐位核对上升与下降、原始强度和最慢端点 |
| strict | 只把该位的 `<= 6gt` 改成 `< 6gt` | 整数刻下最大允许值降为 5gt。原版应报告该位时序违例，值断言仍通过。与 edge 逐格、逐采样比对 |
| quiet | 只将左输入的第 2 位保持为零 | 其余位有激励，目标位缺少上升沿，检查 `NO_TRIGGER` 和总体 `INCONCLUSIVE` |
| collision | 东接收端起点从 X=15 移到 X=11 | 两个固定端点在 (11,0,25) 重叠，检查 `NO_SOLUTION` |
| stalled | 把自动布局的硬上限改成 `<= 5gt` | 本次布线得到 6gt，搜索停在 `SEARCH_STALLED`，没有生成候选 |
| budget | 原源码不变，将搜索上限设为 12 次展开 | 核实际展开次数、停止位置及 `BUDGET_EXHAUSTED` |

`static.json` 保存逐线路由、材料支持和强度复算结果。每例目录保存输入、命令、完整回执与错误输出。`verified.json` 汇总三份原版记录。复核从安装表检查方块、支撑和方向，按实际触点核对每刻操作前后读数，还按方块坐标核对接收端全部电平翻转，独立比较两次边界实验的波形。

本工程是组合接口，不含采样锁和提交锁。W1 的两锁重叠反例适用于采用该内部结构的实现。单铜灯等时钟实现的建立、保持和反馈约束由其寄存器工程检验。
