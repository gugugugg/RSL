# I4 侧向锁定与冻结复验

在 k08 的 Minecraft 26.4.1 离线环境中，三次提交共执行 5 个原版试次，计入同一根任务 150 gt。各试次都完整运行。两处 FAIL 对应有意引入的侧向干扰。

| 调用顺序 | 冻结基准 | 判定 | 实跑试次 | 推进 gt | reuse_check 独立样本 |
| --- | --- | --- | ---: | ---: | ---: |
| sim_run | Relay 的 Isolated | PASS | 1 | 32 | 1 |
| sim_batch | 独立 Probe 的 case-1 | FAIL | 1 | 32 | 0 |
| sim_run | 原组 Probe 和 Quiet | FAIL | 3 | 86 | 3 |

## 复现条件

[Junction.rsl](Junction.rsl) 的整机有 10 格，主通道 Relay 有 6 格。先保存独立 Probe 基准，再冻结 Probe 和 Quiet 的组。把 Side 内一格玻璃换成朝 +Z 的 1rt 中继器，正对主通道 +X 的 2rt 中继器侧面。增量编译成功，影响页确认物理改动 1 格，端口节未变。

组影响页列出同一候选、同一角色下的两份计划和三个试次。Probe 和 Quiet 都有 `case-1`。组页要求用 `sim_run`，只有独立 Probe 页推荐 `sim_batch`。运行前把工作区 Probe 参数从 `[true, false]` 改成 `[false, true]`，把 Quiet 从 `[true]` 改成 `[false]`。再冻结得到新的组号。脚本回读原组和独立单项，核对原计划与每次实际驱动。

Relay 和 Probe 使用相同的 8 gt 准备期，在第 7 gt 拉高 data。独立元件在第 11 gt 导通。原 Probe 的 case-1 在第 2 gt 使侧向中继器通电，第 15 gt 测到 data 和 arm 均为 15、locked 为 true、received 为 0，触发一次断言失败。第 18 gt 侧向中继器断电，第 22 gt 主通道导通，第 24 gt 读到 locked 为 false、received 为 15。单项诊断和原组的该试次记录一致。原组中 Probe 的 case-2 和 Quiet 的 case-1 均通过。

把原组规格号或原组 Probe 成员的运行号交给 `sim_batch`，两次均返回“批次诊断须选一项基准，复测整组请使用 sim_run”。这两次请求各自设置 1 gt 预算以避免误启动。实际均在准备阶段因基准不符被拒，模拟计费为 0。三个报告复判后运行号、规格号、判定不变。诊断记录带 `DIAGNOSTIC_ONLY`，复判新增独立样本为 0。

## 离线核验

[verified.json](verified.json) 列出各项运行号、规格号、成员、计划、驱动、采样值及中继器事件。[k08a.zip](k08a.zip) 收录 MCP 调用请求节选、工具响应、候选、计划、观测、报告、计时与计费记录。解压后可在仓库根目录用 Python 3.10 以上版本核验，无需 Java 和游戏。

```powershell
$here = 'evidence/wide-v14/recheck'
$record = '.lab/wide14/recheck/offline-k08a'
python -X utf8 -B -m zipfile -e "$here/k08a.zip" $record
python -X utf8 -B "$here/verify.py" $record
```

对原始工作目录 `.lab/wide14/recheck/k08a` 和从压缩包解出的记录分别核验，两次生成的 `verified.json` 逐字节一致。

## 重新实跑

在已有离线运行依赖的开发包上，指定 JDK 25 与一个新的工作目录。以下依次执行元件、单项诊断、原组复验、歧义请求和报告复判。原版试次只在 unit、batch、whole 三步启动。

```powershell
$here = 'evidence/wide-v14/recheck'
$kit = '.lab/wide14/k08'
$work = '.lab/wide14/recheck/next'
$java = 'C:\Program Files\Eclipse Adoptium\jdk-25.0.2.10-hotspot\bin\java.exe'
foreach ($phase in 'prepare','unit','batch','whole','ambiguity','rejudge') {
    python -X utf8 -B "$here/run.py" $kit $work --java $java --phase $phase
    if ($LASTEXITCODE -ne 0) { throw $phase }
}
python -X utf8 -B "$here/verify.py" $work
```
