# 时序与历史调试

## 以接收到的信号为准

在机器或元件内写入延时约束。起点、终点和两种边沿共同指明要观察的协议。输入以机器触点实际生效的时刻为准。初始已经为高的端口要先降再升，才会产生上升沿。

```rsl
require latency(start, arrival, from = rising, to = rising) <= 7gt
```

默认按请求先后配对。若实际触发在 0gt、4gt，响应只有 6gt 一笔，第一笔延时 6gt，第二笔到 11gt 仍无响应。响应恰好落在截止刻仍可用。同刻必须有明确的先后关系。同一协议的不同限值共用配对结果，按各自限值分别判读。见[连续两次请求](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/evidence/phase8-v12/timing/projects/pair/src/rack.rsl)。

| `pairing` | 可使用该响应的请求 |
| --- | --- |
| `fifo` 或省略 | 尚未过期且未满足的最早一笔 |
| `merge` | 允许合并的所有未过期请求 |
| `broadcast` | 已在等待同一广播的所有未过期请求 |
| `keyed` | 在指定端口上读到相同标识的唯一一笔 |

合并和广播均须事先声明。同一来源和接收端的响应只对该协议的待处理请求有效。广播涉及不同接收端时，各端分别核对实际到达。

## 乱序响应

```rsl
require latency(start, arrival, from = rising, to = rising,
    pairing = keyed, requestKey = ticket, responseKey = reply) <= 17gt
```

`ticket` 与 `reply` 可以是两个 `Signal<Power>`，也可以是等宽的多位数字信号或总线。强度按实际读数比较，多位标识按位序逐条读取。布尔端口只有高低两态，编译时不能用作标识。

[比较器工程](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/evidence/phase8-v12/timing/checks/keyed.rsl) 用五段中继器传送响应脉冲，另一路比较器传送响应标识。按触发、响应各自所在的采样边界读数配对。重叠等待的两笔请求同号时，无法确认哪一笔得到了响应，报告保留 `LATENCY_AMBIGUOUS_KEY` 与发生冲突的两处边界。缺少标识证据时报告 `LATENCY_KEY_GAP`。两者均不会按有利顺序猜配。前一笔已结束后可以复用标识。

| 请求标识 | 实际触发 | 读到同号响应 | 延时 |
| --- | --- | --- | --- |
| 3 | post(0) | pre(17) | 17gt |
| 7 | post(7) | pre(10) | 3gt |

在 `report.json` 的 `protocols` 查看配对方式、端口、触发和实际响应。每笔记录在 `pairs`，含触发位置、截止时间、是否已配对，以及已取得的响应位置、标识和延时。晚到记录与按时响应分列。`obligations` 保留每条要求各自的判定和来源。

## 边界、时钟与条件检查

- 同一游戏刻先有 `pre` 后有 `post`。要求 12gt 的周期时，`post(0)` 到 `pre(12)` 仍不足 12gt。保持到 `pre(12)` 时，随后的 `post(12)` 动作可以改变数据。
- 接收窗口核对整组信号。报告中 `slowestLane` 是最晚稳定的位，`limitingLane` 是最早失效的位。比较保证区间和实测区间时保留开闭端点。跨独立时钟而未证明同步时，诊断显示具体接收路径。
- `firstRise` 的查询结果区分观测到的沿、完整观测后无沿的 `Ok(None)` 和证据不足的 `Err`。只要求无沿时显式比较 `Ok(None)`。看断言报告时要分清第一次违例、实际到达和求值三个时刻。
- 对主动卸载的区块，只有命令已经生效、区块活动记录显示未加载且没有同时刺激或即时检查时，持续输入核对才跳过相应空白。查询该段信号历史仍会看到读数缺口。
- 未触发分支可写 `uncovered("relay", minimum = 2)`，相对分支内保留必验断言。覆盖按同一条检查、安装范围与标签累计。仅报告的测量成功时没有验收状态。混合规格中的条件断言未触发，依然保留在验收范围内。

## 在原运行中追踪

将 `$report` 指向历史运行目录下的 `report.json`。以下命令先列出输出事件，再取五个边界样本。后续分页把上页返回的 `next` 作为 `--offset`。

```powershell
.\rsl.bat trace $report --view events --port arrival --json
.\rsl.bat trace $report --view waveform --from 0 --limit 5 --json
.\rsl.bat trace $report --view breakpoints --json
```

可用 `试验名@游戏刻:相位#事件序号` 指定一次原生事件，也可将返回的完整 `cursor` 对象存入 JSON 文件。将完整游标用于场景、波形、统计与实例树，它们共享同一记录、试验和相位。切换运行时重新选择该次运行的游标。

```powershell
.\rsl.bat trace $report --cursor '@cursor.json' --view scene --out trace.html --json
.\rsl.bat trace $report --cursor '@cursor.json' --view stats --json
.\rsl.bat trace $report --cursor '@cursor.json' --view instances --json
```

打开生成的三维页，选中迟到沿后可定位历史世界坐标、机器格、实例和源语句。下方的“上游中继器”和“自动中继器”按钮跳转到已观测到的对应事件，点原诊断可返回输出沿。自动放置的中继器还显示插入依据。原生断点记录同时给出触发事件和实际停机位置，单步推进到下一安全边界。

[完整复核方法与样例](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/evidence/phase8-v12/timing/README.md)
