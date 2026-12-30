![RSL 红石语言](.github/assets/rsl-banner.svg)

<p align="center">
  <strong>用 RSL 写红石机器，编译成方块蓝图，再让 Minecraft 逐刻验证。</strong>
</p>
<p align="center">
  <a href="https://github.com/gugugugg/RSL/releases/tag/v1.3">稳定版 v1.3</a>　·　
  <a href="https://github.com/gugugugg/RSL/releases/tag/v1.4-preview.1">预览版 v1.4</a>　·　
  <a href=".github/WORLDS.md">六台机器</a>　·　
  <a href="docs/language.md">语言教程</a>　·　
  <a href="docs/mcp.md">接入 MCP</a>　·　
  <a href=".github/DEVELOPMENT.md">源码与实测</a>
</p>

| [![灯阵上的帆船](.github/assets/worlds/sail.png)](.github/WORLDS.md) | [![夕阳下的刷铁机](.github/assets/worlds/iron.png)](.github/WORLDS.md) | [![仓库顶层的货道](.github/assets/worlds/store.png)](.github/WORLDS.md) |
| :---: | :---: | :---: |
| **图形处理器** · 25,600 盏灯 | **刷铁机** · 64 个单元 | **智能仓储** · 整单出货 |

**[下载六个原版世界](https://github.com/gugugugg/RSL/releases/download/v1.4-preview.1/RSL-six-machines-26.4.1.zip)**　想先看机器跑起来？用 Minecraft Java 版 26.4.1 打开 `G32-Sail`，出生点下方就是帆船。体验包另有深采场、数列处理器和双船游戏，均可直接用原版客户端游玩。[存档安装与操作图解](.github/WORLDS.md)

## 选择工具包

RSL 把机器、环境和测试写进同一份工程。编译器记录每一格的源码位置。测试时，独立的 Minecraft 世界记录端口信号、实体与物品变化。你可以从一次失败追到具体的方块和代码，修改后按原条件复测。

| 版本 | 下载 | 适合做什么 |
| --- | --- | --- |
| **v1.3 稳定版** | [完整工具包](https://github.com/gugugugg/RSL/releases/download/v1.3/RSL-0.1.0-v1.3.zip) · [模组](https://github.com/gugugugg/RSL/releases/download/v1.3/rsl-fabric-0.1.0.jar) | [从零搭机器](https://github.com/gugugugg/RSL/blob/v1.3/docs/guide.md)、跑原版测试、[诊断与复判](docs/v13.md) |
| **v1.4 预览版** | [完整工具包](https://github.com/gugugugg/RSL/releases/download/v1.4-preview.1/RSL-0.1.0-v1.4-preview.1.zip) · [模组](https://github.com/gugugugg/RSL/releases/download/v1.4-preview.1/rsl-fabric-0.1.0.jar) | [逐拍预演逻辑](docs/v14.md)、写 16 位处理器、尝试增量编译 |

两个工具包都包含命令行、MCP 服务、Python SDK、示例和对应的 Fabric 模组。离线编译和复判使用 **JDK 25**。要跑新的原版试验，请按[引擎配置](docs/engine.md)准备 Minecraft Java 26.4.1、Fabric Loader 0.20.1 和 Fabric API 0.170.0+26.4.1。

## 第一台机器为什么迟了两刻？

[双路延时线](examples/twin/src/twin.rsl)用同一个元件搭了两条线路。A 路采用默认延迟 `2rt`，B 路把末端中继器设成了 `3rt`。

```
machine TwinDelay {
    place Lane() as a at (0, 0, 0)
    place Lane(tail = 3rt) as b at (0, 0, 2)
    expose a.src as inA
    expose a.dst as outA
    expose b.src as inB
    expose b.dst as outB
}
```

两路都应该在第 8 游戏刻亮起，实测 B 路却到第 10 刻才亮。解压任一工具包，在根目录打开 PowerShell 7.2 或更新版本，运行下面两条命令。无需启动游戏。

```powershell
$b = .\rsl.bat compile --project examples/twin --test Timing --json | ConvertFrom-Json -AsHashtable
.\rsl.bat locate $b.blueprint --instance b.path.bed --pos 2,1,0
```

输出会把机器坐标 `(2,1,2)` 的中继器追到 `src/twin.rsl` 第 27 行的 `b.tail`。把 `3rt` 调到 `2rt` 后，两路在第 8 刻同时亮起。下面这条命令用随包保存的修复版蓝图和观测记录重新判定，应返回 `PASS  demo.twin.Timing`。

```powershell
.\rsl.bat test --blueprint preview/twin-pass.rsbp --report preview/twin-pass.rsbp.files/report.json
```

[游戏内定位截图](evidence/phase8-v12/operators/records/projection/projection-upstream.png) · [查看四次独立实测](evidence/phase8-v12/portable/verification.json) · [换成自己的机器](docs/guide.md)

## v1.4 试一台 16 位机器

假如按住输入跨过两拍，机器应该受理几次？[WordStep](evidence/prototype-v14/logic/src/WordStep.rsl) 用 `seen` 记住这次请求。只要还没松开，就不会重复受理。

```
let take = request & !busy & !seen & !reset
```

在预览版工具包根目录运行逻辑预演，可以直接查看每个时钟上升沿的寄存器与输出。

```powershell
$t = .\rsl.bat logic-preview bench.word.Issue --project examples/logic-lab --json | ConvertFrom-Json -AsHashtable
$t | Select-Object kind,match,mismatch,unresolved
$t.edges | ForEach-Object { $_.outputs }
```

原工程经过 **10 个上升沿，31 次检查全部匹配**。去掉 `& !seen` 后，预演和原版实测都在第 5,600 游戏刻发现游标提前走到了 2，预期是 1。[按教程复现这次错误](docs/v14.md)，再检查信号是否在接收沿之前到达。

[完整 R16 处理器](evidence/wide-v14/r16/README.md)有 256 个程序字、16 个数据字和 29 条指令。7 个程序做过逻辑预演，其中 4 个通过原版实测。增量编译在部分小工程里仍慢于完整重建，详见[实测与限制](RSL-v1.4-开发与实测.md)。

[下载 R16 样机与原始观测](https://github.com/gugugugg/RSL/releases/download/v1.4-preview.1/RSL-v1.4-preview.1-R16-sample.rsproj) · [离线复判 39,000 游戏刻](docs/v14.md#直接重开-r16-实测档案) · [下载复现材料](https://github.com/gugugugg/RSL/releases/download/v1.4-preview.1/RSL-v1.4-preview.1-evidence.zip)

## 让外部客户端使用 RSL

把 MCP 客户端的工作目录指向工具包根目录，以 `rsl.bat mcp` 启动标准输入输出服务。模型由客户端选择，RSL 无需模型账号或密钥。游戏内可以投影、选格定位和施工。

1. 用 `project_inspect` 打开 `{"project":"examples/twin"}`，查看工程入口和测试。
2. 对 `Timing` 调用 `design_check` 和 `design_compile`。保存 `candidateId` 与 `specId`，指定接下来要验证的机器和要求。
3. 通过 `sim_run` 启动试验，用 `job_result` 取回结果。已有报告可以直接交给 `design_diagnose`，再用 `trace_read` 核对原始观测。

[完整 MCP 配置与调用示例](docs/mcp.md) · [工具参数](docs/tools.md) · [Java 与 Python 接口](docs/sdk.md)

## 继续探索

| 目标 | 入口 |
| --- | --- |
| 编写元件、组合机器 | [语言教程](docs/language.md) · [参数化阵列](docs/stage1.md) · [自动接线](examples/berth/README.md) |
| 设计试验、比较两次运行 | [测试体](examples/validation/README.md) · [时序和观测](docs/timing.md) · [验收复核](docs/review.md) · [反馈策略](docs/stage2.md) |
| 测量农场和物流 | [环境与产量](docs/farm.md) · [回放与分支](docs/history.md) |
| 把机器放进世界 | [投影和施工](docs/build.md) · [原版运行](docs/vanilla.md) · [工程交换](docs/packages.md) |
| 阅读源码和验收记录 | [构建与模块索引](.github/DEVELOPMENT.md) · [v1.3 验收](evidence/v1.3/README.md) · [v1.4 复现](evidence/wide-v14/README.md) |
