# D3 物流回读

在工程根目录使用 JDK 25。下面的命令使用同一套工具和工作目录。首次编译时选一个新目录。

```powershell
python -B -X utf8 evidence/wide-v14/flow/native.py KIT WORK --phase compile
python -B -X utf8 evidence/wide-v14/flow/native.py KIT WORK --phase run
python -B -X utf8 evidence/wide-v14/flow/replay.py KIT WORK
```

将 `KIT` 换成解压的工具目录，将 `WORK` 换成工作目录。只有第二条启动原版服务端。第三条通过 Python SDK 和 MCP 重开两份原生记录，以及六台机器里封存的三份历史报告。加 `--serve` 可复查同一批输入。输出保存在工作目录的 `flow-MCP.json` 和 `flow-serve.json`。

## 读结果

先用 `design_diagnose(view="explain", section="flow")` 读检查目录，再把原行的 `trial` 和 `planCheckIndex` 一起传回去。完整批次、转移、设备等待、缺口和库存读数在 `flow` 分页中。下一页沿用同一组筛选、页长和 `pageRef`。原始观测使用同一成员的 `trace_read(view="evidence", evidenceRef=...)` 回读。

- `Revisit` 的一次原版运行中，1 枚铜锭经过 12 次转移，6 次进入接收漏斗，去重首次送达 1 枚。90gt 时它已回到起始漏斗。首次转移耗时 8gt，之后相邻转移各隔 7gt。
- `Deadline` 在 12gt 检查 7 枚绿宝石。第一次搬运发生在 8gt，桶内只有 1 枚，漏斗内还有 6 枚，这项检查应失败。56gt 到齐，72gt 的第二次检查通过。等待记录显示漏斗冷却，未观察到接收端拒收。
- `OneForm` 的铁剑在 873gt 离开后去向未知，934gt 有一次来源未明的创建。页面保留两个缺口。`QuickOrder` 无法唯一配对的转移没有单件耗时。`FirstDelivery` 的 125 枚铁锭是截止库存，31 个掉落批次可在明细逐批核对。

`delivery.firstDelivery` 沿用原判定器对冻结批次的去重范围。`delivery.intake` 统计指定目标和物品的全部进入量，可能包含其他批次及回流。`SAME_ITEM_ONLY` 只表示同类物品。`UNASSIGNED_MOVEMENT` 表示看到了转移但不能归到选中批次。混合来源的各持有位置分别给出范围，合计时应读取原报告对整个目标集合的联合结果。
