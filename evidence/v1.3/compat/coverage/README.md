# 解释对象和证据覆盖

[KilnCoverage.java](KilnCoverage.java) 使用 `RslApi` 读取 `design_diagnose(view=explain)` 和 `trace_read(view=evidence)`。[复算摘录](coverage.json) 只保留问题下标、命中的对象、页数、缺口和试次内的操作号。下标从零开始。

三炉工程为 `kiln.ceramic.Inspect`，两次试次分别装入 2 和 3 个中路原料。原件保留归档及索引。缺失和未加载两种对照均在独立副本中修改第一试次第 241 刻 `post` 的观测，用原冻结场景与候选重新求值，重建压缩历史，随后由两个视图复判。双路信号使用旧修订的 `demo.twin.Timing`。所有变体均为离线复算。

## 结果

原始三炉检查 3 的第一个比较已经满足，第二个比较实际读到 0，目标为 2。问题的对象与通用引用都指向第二格 `[12,3,-4]`。当中间格缺失，解释仍标示该位置，已通过的比较仅在 `comparisons` 中可见。检查 6 的两个操作数都来自实测，保留两条读取记录的独立引用，分别回读到横坐标 11 和 13 的库存。检查 1 的引用回读到第 21 刻 `post` 的 `lit=false`。

检查 4 和 5 的库存证据均逐条翻页。下表的点数仅计入求值实际访问的位置，解释页和证据页的缺口明细逐项一致。

| 第一试次 | 访问点数 | 有记录 | 可用 | 覆盖 | 判定 |
| --- | ---: | ---: | ---: | --- | --- |
| 原件 | 3 | 3 | 3 | `COMPLETE` | `FAIL` |
| 删除第三格采样 | 3 | 2 | 2 | `PARTIAL / UNSAMPLED` | `INCONCLUSIVE` |
| 第三格未加载 | 3 | 3 | 2 | `PARTIAL / UNLOADED` | `INCONCLUSIVE` |
| 删除第二格采样，求值在该格中止 | 2 | 1 | 1 | `PARTIAL / UNSAMPLED` | `INCONCLUSIVE` |

运输指标下的 `relatedEvents.evidenceRef` 以每页 1 条分别回读 7 和 8 笔搬运。两试次第 8 刻都有操作 23 至 26，合页与各自原始事件同序且内容相等。将第一试次的页签用于第二试次收到 `STALE_PAGE`。两试次各自回读 2 条场地区块记录。

双路旧案的 `outB` 第 8 刻至第 10 刻上升前后的五个读数为 0、0、0、0、15。准备阶段只让首个条件失败时，引用只含 `outA` 的 `setupSamples`。保留同名触点而删除 `outB` 的断言读数时，解释给出 `SIGNAL_SAMPLE_MISSING`，可用采样为零，此项没有通用引用。

## 复现

使用 Java 25，在仓库根目录给出工具包、两个封存工程和运行号。若只复验三炉，省略最后两个参数。工作目录存放独立副本，原工程不会被写入。

```powershell
$kit = (Resolve-Path .lab/v13/kit06).Path
$work = (New-Item -ItemType Directory -Force .lab/v13/compat/coverage-replay).FullName
$env:RSL_HOME = $kit
$env:RSL_LIBRARY = "$kit/library"
$env:RSL_STATE_HOME = "$work/state"
java -cp "$kit/tools/lib/*" evidence/v1.3/compat/coverage/KilnCoverage.java `
  .lab/v13/kilns/A05/project run-dfc32295-8f24-4bc8-ab7b-b678c6725d38 $work `
  .lab/phase8-v12/twinSeal2/original .lab/phase8-v12/twinSeal2/runs/run-3080c221-c0ec-46b8-bd5c-9b0b6b96ff4d
```

`kit05` 独立副本优先加载单独编译的 `EvidenceData` 进行首轮复核。随后直接使用 `kit06` 完整副本复验，七组摘录与首轮一致。这里保存的是第二轮结果。
