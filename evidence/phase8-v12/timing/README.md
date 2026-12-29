# 时序、验收与历史轨迹复核

这里覆盖 R405 至 R408 和 R414。[独立工程](projects) 提供 14 个基础场景，[补充工程](checks) 配合 [supplement.py](supplement.py) 检查接收窗口、多轮覆盖、显式配对和调试速度。四位计数器沿用逻辑工程的 `CounterTiming`。判读按场景中冻结的 `timingSemantics` 选择，旧场景沿用原判读方式。

## 首轮发布包实测结果

`release-01` 的[原生记录](records.zip)包含 20 个独立时序工程和 1 份逻辑套件的四位计数器运行。[逐项结果](summary.json)中有 11 项通过、6 项按设计检出失败、3 项因缺少触发、时钟同步依据或唯一标识而未判定，另有 1 项纯测量。用这版发行包重新读取每份蓝图、规格和观测，[21 份原判与复判](replayed.json)逐项一致。

[编译检查](declarations.json)涵盖 8 个合法写法和 14 个预期报错。另有 [82 项时序对照](timing-controls.json)、[12 项整组判定](group-controls.json)和 [3 项输入归因](input-controls.json)。这些对照复用原始波形或在内存中改动指定片段，单独统计。

下载并打开[三维追踪页](trace.html)，点“自动中继器”可查看[上游事件和插入原因](upstream.png)。[历史查询结果](history-check.json)保留分页、同步游标、跨记录拒绝和来源坐标。[接收端改线复核](receiver.json)可与开发期间的[原始差异](receiver-before.json)对照。

## 从包和记录复算

在仓库根目录使用 PowerShell、Python 3 和 JDK 25。脚本默认取 `dist/RSL-0.1.0-v1.2-stage8`，也接受 `--kit` 指定其他包目录和 `--jdk` 指定 JDK 根目录。每次将 `--work` 指向新的工作目录。

```powershell
$timing = 'evidence/phase8-v12/timing'
python -B -X utf8 "$timing/review.py" --work .lab/timing-review
```

[review.py](review.py) 在工作目录展开 `records.zip`，检查运行、候选、规格、方案和实测边界。它用包里的 `Judge` 根据每份原始观测重新计算判读，比较断言、诊断、延迟配对和覆盖，再运行离线对照程序和 `rsl.bat trace` 历史查询。输出包括 `summary.json`、`replayed.json`、`timing-controls.json`、`group-controls.json`、`input-controls.json` 和 `history/history-check.json`。可用 `--records` 指定另一份同结构归档。相同档案的 `profile.json` 合并保存在 `profiles/<profileId>.json`。

输入对照取自[原生采集工程](../native)的 `backfeed01`。复核所用的蓝图、场景和观察已随时序记录放入 `controls/backfeed01`，也可以用 `--backfeed` 直接指定另一份对应目录。原记录中夹具输出为 0，触点受机器内部红石块反灌而读到 15，判机器失败。对内存副本改错触点地址判执行器错误，单独去掉反灌定位则判证据不足，三项都排除依赖的输出结论。

在具备包所需本地引擎和离线缓存的环境中，可以从源码重新取得记录。调试用例会等待原生控制器实际暂停后再发出单步、调速和继续命令。

```powershell
python -B -X utf8 "$timing/review.py" --fresh --work .lab/timing-fresh --pack .lab/timing-fresh.zip
```

[run_timing.py](run_timing.py) 可单跑选定工程。以下命令只重跑连续两次请求和截止点相等的场景。

```powershell
$kit = 'dist/RSL-0.1.0-v1.2-stage8'
python -B -X utf8 "$timing/run_timing.py" --kit $kit --results .lab/timing-pair pair deadline
python -B -X utf8 "$timing/verify_timing.py" .lab/timing-pair --cases pair deadline
python -B -X utf8 "$timing/declarations.py" --kit $kit --out .lab/timing-declarations
python -B -X utf8 "$timing/supplement.py" --kit $kit --out .lab/timing-registers --case offset
python -B -X utf8 "$timing/supplement.py" --kit $kit --out .lab/timing-labels --case keyed
```

## 原生记录检查

| 场景 | 预期判定 | 从观测核对的事实 |
| --- | --- | --- |
| `tighter`、`looser`、`deadline` | FAIL、PASS、PASS | 输入在 post(0) 生效，输出在 pre(6) 上升。6gt 分别与 3gt、9gt、6gt 比较 |
| `dual` | FAIL | G02 同一响应只配一次。3gt 条件失败，9gt 条件通过 |
| `pair` | FAIL | 0gt 和 4gt 触发。6gt 响应归第一笔，第二笔到 11gt 仍无响应 |
| `keyed` | INCONCLUSIVE | 两轮。第一轮按实际标识倒序配对，第二轮在前一笔尚未结束时复用标识 7，保留冲突的两处边界 |
| `negative`、`swapped` | FAIL | G06 到 12gt 完整无沿。交换左右式后仍在 6gt 首次违例，实际沿时间留空 |
| `oknone` | PASS | G07 查询明确要求 `Ok(None)` |
| `untriggered` | INCONCLUSIVE | 无沿查询成立，必须验证的延迟路径没有触发 |
| `measurement` | 纯测量 | 保留首次上升和输出电平，成功时无验收状态 |
| `recovery`、`event` | PASS | 等待首次成立即返回。读取上升事件紧邻的信号值，下一次等待从已消费游标之后开始 |
| `route` | FAIL | 第一处违例 10gt，实到 12gt，求值 20gt。末级和自动插入的中继器分别对应 `src/rack.rsl` 第 15、16 行 |
| `debug` | PASS | tick(6) 触发，post(6) 停机，单步到 post(7)。与 `looser` 逐边界及逐事件核对，原生时间以各自起点为零 |
| `counter` | PASS | 22 个实际上升沿。post(96) 读取 0111，post(104) 整组读取 1000 |
| `register`、`offset` | PASS | 改动真实数据线和钟线长度，两个实例分别核对 250gt 和 260gt 最小周期。接收端逐位检查实际稳定区间 |
| `domains` | INCONCLUSIVE | 两个独立输入直接驱动两级时钟，记录可见的输出和缺少同步依据的 `send.y → take.x` 路径 |
| `triggers` | PASS | 三轮分别未触发、触发、触发。标签 `relay` 最低两次，三条测量与必验断言一并保留 |
| `fast` | PASS | 全程 4 倍速，与原速的 `looser` 和含单步的 `debug` 对比每个边界、末样和原生事件次序 |

## 显式配对

[比较器工程](checks/keyed.rsl) 的第一轮在 post(0)、post(7) 读到请求标识 3 和 7，在 pre(10)、pre(17) 读到响应标识 7 和 3。实测的两笔配对分别为 0→17gt、7→10gt。第一笔恰好达到约定上限。第二轮在同一组触发和响应边界上给了两个相同的请求标识。报告保留冲突位置，给出 `LATENCY_AMBIGUOUS_KEY`。在首轮记录的内存副本中去掉第 10 刻的标识读数，判读应为 `LATENCY_KEY_GAP`。

[declarations.py](declarations.py) 通过公开编译命令核对可选的 `fifo`、`merge`、`broadcast` 以及缺少标识端口、使用布尔口和未知配对方式。对照程序在 `pair` 的实际波形上分别声明合并和广播，核对这两种关系允许两个等待中的请求使用同一笔响应。原始 `pair` 的默认规则只允许最早一笔使用它。

## 同一电路的接收强度

[改线前后记录](receiver-before.zip) 保存开发期间两次发现问题的运行。`base` 使用 kit8，`longer` 使用 kit8b 引擎及当时独立编译的编译器与判读类。两份材料各含当时的源文件、冻结场景、蓝图、原生观测和报告。运行下列命令可单独复算[差异](receiver-before.json)。

```powershell
python -B -X utf8 "$timing/receiver.py" --out .lab/timing-receiver.json
```

第一次 `take.x` 收到强度 12，末格粉线还剩 1。改长线后触点强度 11，内部第 11 格粉线没有升高，第 12 格的中继器没有工作。在 pre(353) 观察到输入为真，要求到 pre(381) 输出为真时实测仍为假。检查程序读取每台机器的变换和挂载位置，逐格对应世界事件。用 `--runs .lab/timing-registers` 还能核对修复后同一改线工程中综合端口的最低驱动、真实触点读数及中继器事件。

[逻辑套件](../logic) 中的 `TightSetup` 使用同一条数据线，把接收端建立要求提高到 320gt。数据在 pre(20) 发出，pre(33) 时触点仍低，pre(34) 到达，pre(353) 取样。建立时间只有 319gt。即使输出随后为高，记录一直覆盖到 post(721)，该项仍以 `SETUP` 归入接收端 `take.x`。

## 多轮覆盖

`uncovered("relay", minimum = 2)` 放在条件未触发的分支。对应断言和门控条件由冻结脚本保存，省略 `minimum` 时要求至少一次。计数按标签、语句、检查和安装范围隔离。其他朝向的成功不抵次数，后续成功不能抵消已经触发过的失败、证据缺口或必验行缺失。具体见 [triggers.rsl](checks/triggers.rsl)。

## 离线对照与查看

[TimingControls.java](TimingControls.java) 使用原生记录的内存副本、局部事件序列和窗口条件，检查缺样本、证据可独立证明的时间界、零偏移、建立保持、最小周期和脉宽、接收强度与跨级覆盖。[GroupControls.java](GroupControls.java) 组合真实成员和一份经修改的输入读回，检查错误、失败、未覆盖、未执行、纯测量和嵌套择一。两份对照的数量与原生试验次数分别统计。

打开工作目录下 `runs/route/trace-*.html` 查看离线三维页。点“自动中继器”回到上游事件，可看到世界坐标 (53, 75, 98)、机器格 (21, 1, 2)、生成位置和插入理由。点原诊断返回迟到沿。拖动旋转，按住 Shift 拖动平移，滚轮缩放。准备区段有底色，空白波形表示缺样本。记录中的断点包含触发位置和实际停机位置。

[trace_controls.py](trace_controls.py) 用 `route` 的事件游标同步查询波形、场景、统计和实例，比较试验、相位、事件及样本，核对自动插入的中继器位置和源码。再把完整游标交给 `debug`，不同运行应返回 `TRACE_EVIDENCE_MISMATCH`。切回原记录后坐标和事件序号应保持一致。
