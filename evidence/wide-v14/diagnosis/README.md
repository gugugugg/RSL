# D1 · 封存要求与断言复核

从[原查询摘录](../../../六台机器/复盘/查询摘录.json)指定的三份 ZIP 读取成员报告、场景、蓝图与观测。使用 Python 客户端的 `design_diagnose(view="explain", section="requirements")` 离线复判。下表列原生历史记录的复核结果。

| 测试 | 原报告检查数 | 值断言 | 待核项 | 问题 | 事件缺口 |
| --- | ---: | ---: | ---: | ---: | ---: |
| FirstDelivery | 4 | 2 | 4 | 0 | 0 |
| OneForm | 15 | 15 | 1 | 0 | 2 |
| QuickOrder | 9 | 9 | 1 | 0 | 0 |

三份成员的 `assertionStatus` 都为 `PASS`，总体 `verdict` 都为 `INCONCLUSIVE`。这里的 `verified` 表示原报告和冻结证据复判相符，待核项仍须补证。

`FirstDelivery` 在第 0 刻核对铁锭数量为 0，在第 24,000 刻核对数量大于 0。原报告同时统计了两次连接协议检查。第 75 至 78 行的三个村民和一个僵尸位于 `cells[0].beds`，生成索引为 `i=0`。蓝图载有声明位置和默认姿态尺寸，档案没有给出对应安装时刻的实际碰撞结论。另两份报告各有一条铜傀儡姿态占用待验，均源自各自工程的 `src/Clerk.rsl` 第 9 行。`OneForm` 的转运事件缺口单列。

## 读取结果

- [结果摘录](results.json)保留运行号、来源、检查数量、逐项比对与分页复读开销。用 `reportRequirementIndex` 按原下标读取，重复声明保留。页面只展开本页的记录，`counts` 与 `total` 对应整个成员。
- `valueAssertions` 区分逐条值断言与其余检查，列出前 20 条值断言和原报告下标。能够唯一对应的断言给出冻结测试位置。纯测量没有适用值断言时显示 `NOT_APPLICABLE`。
- 旧测量来自 [v1.2 终端归档](../../phase8-v12/native/terminal.zip) 的 `runs/measure01`。旧报告未写待核字段，`counts.requirements` 和 `total` 均为 `null`。给临时副本明确写入空数组后，复判确认 0 项，测量仍无验收判定。
- 只修改临时副本，分别核对要求缺失、被改为空、重复、换序、源行变化、断言状态缺失及状态被改。原报告项和独立复判不一致时 `verified=false`。只保留报告时显示原文、历史判定和缺件，未观测要求没有事件引用。
- 三份 ZIP 未保存任务协调账本。`fixtureSummary` 使用 `FirstDelivery` 的真实报告和原始回执，通过临时账本检验摘要选择。`cancelledGroupFixture` 在同一根任务上增加一条取消的组提交，核对它只列自己的未完成成员。临时账本不计为新试次。

## 新原生记录

用 `k02` 随包 SDK 通过 MCP 查询 [bench.word.Issue 第 3 次提交](native-summary.json)。同一根任务已有后续提交，指定 `attempt=3` 仍选中原成员 `run-d067afb1-6060-4b05-b871-09393c491dfd`。摘要返回 `viewVersion=2`、`verdict=PASS`、`unverifiedRequirementCount=0` 和空的 `unfinishedMembers`。

成员的 `report.json` 和原生执行回执均明确写入 `unverifiedRequirements=[]`，33 项检查逐项相同。原件未另写 `assertionStatus`，摘要保留 `null`。本次查询只读取摘要与原报告，`fullDecodes=0`，`observationBytes=0`。

## 复现

在仓库根目录使用已生成的 `rsl-tools/build/install/rsl/lib` 和 JDK 25 复核。以下命令对应本机安装的 JDK。

```powershell
$jdk = Get-ChildItem 'C:/Program Files/Eclipse Adoptium/jdk-25*' | Select-Object -First 1
python -B evidence/wide-v14/diagnosis/replay.py --java "$($jdk.FullName)/bin/java.exe"
```

[复核脚本](replay.py)默认通过 MCP 调用。复核发行包时用 `--kit` 指定包含新版工具与 Python SDK 的发行目录。使用已单独编译的类时可追加 `--classes` 指定类目录，此时从仓库读取 SDK，在 JAR 前加载这些类。临时材料和默认输出位于 `.lab/wide14/diagnosis`。脚本按运行号选取必要文件，复判过程中不启动游戏。
