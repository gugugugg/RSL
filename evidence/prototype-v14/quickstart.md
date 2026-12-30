# RSL v1.4 技术原型

本包使用 JDK 25。进入解压目录，用 PowerShell 7 运行下列命令。逻辑预演直接读随包的测试体，原版试验沿用本机已有的 Minecraft 26.4.1、Fabric 和 Loom 缓存。

`例一`　预演一台 16 位的四字机器。在源文件 [WordStep.rsl](logic/src/WordStep.rsl) 的 `image` 中交换指令，保留原期望即可定位改变发生在哪一拍。

```powershell
$project = '.\examples\logic-lab'
$trace = .\rsl.bat logic-preview bench.word.Issue --project $project --json | ConvertFrom-Json
$trace | Select-Object kind,match,mismatch,unresolved,firstMismatch
$trace.edges | Select-Object edgeIndex,requestedGt,outputs
```

初版程序的 31 个值检查都应匹配。`kind=logic` 及空的 `verdict` 表示尚无原版结论。这个 16 位例子的通用物理布局超出所给时序。可运行的原版例子从下面两台小机器开始。

`例二`　[握手寄存器](logic/src/Mailbox.rsl)有长按、忙后受理和两次同值提交。

```powershell
$project = '.\examples\logic-lab'
$built = .\rsl.bat compile --project $project --test bench.slot.Issue --json | ConvertFrom-Json
.\rsl.bat test --project $project --blueprint $built.blueprint --spec-id $built.specId --root-job-id $built.rootJobId --json
```

`例三`　[三行四位字阵列](logic/src/Bank.rsl)的同址读写按旧值提交。单根、单试次分层逻辑的普通原版试验会自动压缩内部电气事件，主事件流记录驱动、端口和存储。原型的常规历史查询只比较主事件。

```powershell
$project = '.\examples\logic-lab'
$built = .\rsl.bat compile --project $project --test bench.bank.ReadWrite --json | ConvertFrom-Json
.\rsl.bat test --project $project --blueprint $built.blueprint --spec-id $built.specId --root-job-id $built.rootJobId --json
```

[两级寄存器](logic/src/Receiver.rsl) 的 `bench.delay.Boundary` 默认满足建立时间。用 `--test-parameters @文件名` 传入 `{"late": true}`，输出仍正确，接收端会报 `SETUP`。

MCP 启动方式仍是 `rsl.bat mcp`。`logic_preview` 提交作业，`job_result` 的 `view="logic"` 可分页读取检查点。翻页要传同一 `attempt`、`limit`、`pageRef` 和上页 `next` 指定的 `offset`。Python 入口为 `sdk/python/rsl.py` 的 `Client.logic_preview`。这个原型支持单根、纯组合或单时钟的值预演。涉及世界的操作会标记覆盖范围。既有项目继续读自己的修订锁。

下方为沿用的 v1.3 使用指南。
