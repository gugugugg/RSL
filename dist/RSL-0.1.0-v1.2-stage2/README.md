# RSL 0.1.0 上手指南

本包构建为 `v1.2-stage2`，保留语义修订 `rsl-1.0-draft.2`。第一次使用时可从双路延时线开始。要验证自己或 AI 改过的机器，按[同组复测教程](docs/stage2.md)锁定要求、换候选和查原始事件。[参数化阵列](docs/stage1.md)介绍语法树与实际入参。

RSL 用一份 `.rsl` 源码描述空间、元件、机器、运行环境和验收条件。编译器生成独立蓝图 `.rsbp`。Minecraft 服务端执行动作并记录信号，判定器按冻结规格检查。游戏里可以从波形找到故障格，再查看该格来自哪一行源码。

适用环境为 Windows、Minecraft Java 26.4.1、Fabric Loader 0.20.1、Fabric API 0.170.0+26.4.1 和 Java 25。命令示例在解压后的工具包根目录，用 PowerShell 7.2 或更新版本执行。建议将工具包留在可写目录。

## 先在游戏中看两条延时线

1. 把 `mods/rsl-fabric-0.1.0.jar` 放到对应 Fabric 实例的 `mods` 目录。该实例也需要上面的 Fabric API。多人施工时服务端也要装模组，服务器和客户端各自使用相同蓝图。
2. 在实例根目录创建 `config/rsl`，把工具包 `preview` 下的两个 `.rsbp` 文件和两个同名 `.rsbp.files` 文件夹一起放进去。保留旁边的报告目录才能查看波形。
3. 进入主世界。在空旷处加载故障样例。下面坐标是实测使用的落点，站到附近即可看到投影。

```text
/rsl load twin-fail.rsbp
/rsl origin 0 80 0
/rsl report
```

查看 B 路。原要求第 8 游戏刻上升，实际是第 10 刻。使用“定位事件”可追到输出粉线 `(3,81,2)` 和上游中继器 `(2,81,2)`。关闭波形，对准该格按 `K`，可核对 `src/twin.rsl` 第 27 行的 `b.tail`。再执行 `/rsl load twin-pass.rsbp` 和 `/rsl report`，两路均为 8gt。`O` 切到下一份蓝图。

| 想做的操作 | 游戏命令 |
|---|---|
| 列出蓝图、查看当前候选信息 | `/rsl list`、`/rsl info` |
| 向东移动一格、锁定或解锁当前分区 | `/rsl nudge 1 0 0`、`/rsl lock` |
| 改为上方 +Y、前方 +Z、无镜像 | `/rsl orient +Y +Z none` |
| 只看世界第 81 层、恢复全高 | `/rsl slice 81`、`/rsl slice all` |
| 隔离 B 路、恢复全部元件 | `/rsl isolate b`、`/rsl isolate all` |
| 查看当前维度的多个已定位分区 | `/rsl parts all` |
| 跳到下一个现场冲突、隐藏或显示 | `/rsl conflict`、`/rsl hide`、`/rsl show` |

加载和移动投影不会放置方块。要在世界中建造，按[施工说明](docs/build.md)先预览、核对材料和现场，再选择生存辅助、生存自动建造或创造放置。`apply` 和 `resume` 会改变世界。

## 用命令行编译和查看原始记录

下面三步只需要 Java 25。压缩包解压后直接运行，保留整个目录结构。

```powershell
.\rsl.bat check --project examples/twin
$c = .\rsl.bat compile --project examples/twin --test Timing --json | ConvertFrom-Json
.\rsl.bat locate $c.blueprint --instance b.path.bed --pos 2,1,0
```

第一次编译应得到 16 格。随后直接查看包内记录，最后一条指令只对原有轨迹重新求值。

```powershell
.\rsl.bat trace preview/twin-fail.rsbp.files/report.json --port outB --from 7gt --to 10gt --json
.\rsl.bat diff preview/twin-fail.rsbp preview/twin-pass.rsbp --json
.\rsl.bat test --blueprint preview/twin-pass.rsbp --report preview/twin-pass.rsbp.files/report.json
```

`gt` 是游戏刻，`rt` 是红石刻，这个样例里 1rt 等于 2gt。两份候选只有局部坐标 `(2,1,2)` 的中继器延迟不同。第一个测试故意保留错误，适合练习从报告追到源码。

## 在独立世界中复测与修复

先按[离线引擎说明](docs/engine.md)检查本机已有的游戏服务端、Fabric 和 GameTest 依赖。发行包里没有游戏本体。运行测试时只为这轮实验创建独立世界。

```powershell
.\scripts\Prepare-Engine.ps1
.\rsl.bat test --project examples/twin --blueprint $c.blueprint --spec $c.spec --offline
```

上面这次输出 `FAIL` 和退出码 1 是样例预期。接下来只改已获准的 `b.tail`，沿用旧测试。CLI 将编辑内容写进新候选的 `edits.json`，保留原工程。

```powershell
$change = Join-Path (Split-Path $c.blueprint) 'change.json'
'[{"path":"b.tail","before":"3rt","value":"2rt"}]' | Set-Content $change -Encoding utf8
$fixed = .\rsl.bat patch $c.blueprint --project examples/twin --baseRevision $c.revision --changes "@$change" --json | ConvertFrom-Json
.\rsl.bat diff $c.blueprint $fixed.blueprint --json
.\rsl.bat test --project examples/twin --blueprint $fixed.blueprint --spec $c.spec --offline
```

应得到 `PASS`。保留两次运行的 `report.json` 和 `observations.json` 可按实际 `runId` 回查。`STATIC_OK` 表示生成成功。`FAIL` 指实测违反验收，`ERROR` 指输入、工程或执行错误，`INCONCLUSIVE` 表示缺少判断依据。纯测量仅报告测量值。

## 验证整包能否复用

```powershell
.\scripts\Test-Portable.ps1 -ReplayOnly
.\scripts\Test-Portable.ps1
```

第一条在空外部库下解开 `examples/twin-pass.rsproj`，核对归档判决，重新编译修复后的源码并比较物理差异。第二条额外启动离线引擎，对同一份蓝图实测，核对全部 50 个边界样本和 16 个事件。每次输出到新的 `out/portable-*`，结论写在 `comparison.json`。在另一台电脑使用其本机的引擎依赖运行同样的命令即可。

## 从自己的机器开始

- [语言教程](docs/language.md)涵盖语法、端口、坐标、时序与测试体。`examples/validation` 提供库存、实体、纯环境和同刻事件样例。
- [工具与接口](docs/tools.md)介绍命令行、Java、Python、MCP、后台任务和调试。[元件和交换](docs/packages.md)说明工程锁、候选库、`.rsproj`、NBT 和 `.litematic`。
- [游戏内助手](docs/assistant.md)说明如何接入本地工具、限定修复范围和选择模型。默认关闭模型。编译、复判、实测和投影均可独立使用。
- 空间和布局可看 `space`、`cascade`、`crossbar`，数字电路可看 `logic` 和 `implementation`。物流与跨维度可看 `sorter`、`farm`、`relay`。农场统计、跨维度联动和快照复现实验使用源码工程内的专门脚本。

根任务默认有 5,000,000 个工作单位，包含生成、搜索、实测与重试。具体用量见每次响应的 `budget`。旧版规模实验的数值见源码工程的历史记录。

