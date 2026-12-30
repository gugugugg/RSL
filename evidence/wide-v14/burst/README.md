# 寄存器快速翻转和计数器备选

在仓库根目录执行。将 `KIT` 换成解压的工具包，将 `WORK` 换成新的工作目录。先做静态编译与逻辑预演，原版引擎空闲后再按候选运行。每组各启动一次试验，顺序执行。

```powershell
$env:RSL_ENGINE_HOME = (Resolve-Path '.lab/engine-portable-test/备用引擎').Path
$env:RSL_DIRECT_ENGINE = '1'
$env:RSL_ENGINE_TIER1 = '0'
python -B -X utf8 evidence/wide-v14/burst/replay.py KIT WORK --static
python -B -X utf8 evidence/wide-v14/burst/replay.py KIT WORK --run-built
python -B -X utf8 evidence/wide-v14/burst/replay.py KIT WORK --verify-only
```

首步可用 `--cases counter` 只测计数器。不给阶段参数时一次完成预演、编译和原版试验。`--run-built` 沿用已编译的候选，只运行缺少试验结果的组。`--verify-only` 只读已有原版记录并重建摘要。

## 波形

[Burst.rsl](Burst.rsl) 使用初值为假的单比特寄存器，在时钟上升沿采样数据。四组共用同一设计，初始等待 160gt。时钟在 160gt 上升、200gt 下降。64gt 检查输入和初值，192gt 和 320gt 检查寄存器输出。

| 组别 | 数据输入 | 预期输出 |
| --- | --- | --- |
| `burst` | 从 0gt 起高 4gt、低 4gt，重复 8 次 | 低 |
| `inverse` | 从 0gt 起低 4gt、高 4gt，重复 8 次 | 高 |
| `low` | 始终为低 | 低 |
| `high` | 始终为高 | 高 |

两组翻转的最后一次变化都在 60gt，恰好留出 100gt 建立时间。数据在采样后保持到 320gt。每组逐刻核对 481 个动作后采样点的驱动、接点和实际读数。核对原版档案、候选、规格、试次身份，再从壁挂火把的状态事件追到蓝图格和源语句。

默认要求各组原版通过。复现 1rt 旧实现时，在执行试验或复读时加 `--reference`，要求两组快速翻转都出现错误输出、192gt 的 `OUTPUT_VALID` 和覆盖采样沿的火把八次熄灭后 160gt 无重燃记录。两组静态输入仍须通过。原版报告和摘要保留各自的真实判定。

修复版可加 `--against OLD_WORK`。脚本核对新旧修订、设计、档案、规格和端口，逐格验证九支中继器延迟从 1rt 调至 3rt，计数器没有物理改动。若两侧都有原版记录，还会比对 962 个动作前后采样点的输入接点与驱动。`comparison.json` 记录改动位置与新旧时序估计，`summary.json` 记录各组结果、输入跳变、输出检查、火把事件和诊断。`maxTorchOffIn60Gt` 取正文中单支火把在任意相距不超过 60gt 的区间内的最大熄灭次数。

## 计数器

复制工具包的 `examples/logic` 工程，保留原来源和依赖，仅将清单和锁里的语义修订置为 draft.4。用 `demo.logic.CounterTiming` 和 `expansions=1` 编译。检查选择了 `parallelCopperToggle`，记录实际搜索展开次数和其他备选的排除原因。计数器只做编译回归。
