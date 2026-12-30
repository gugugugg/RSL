# RSL 红石语言 · v1.4 预览版

用 RSL 描述红石机器、运行环境和验收条件。编译器把源码变成能追到每一格的蓝图，Minecraft 在独立世界执行测试。外部客户端通过 MCP 查库、编译、读逐刻事件，比较候选，复测修改后的机器。

**[下载 v1.4-preview.1](dist/RSL-0.1.0-v1.4-preview.1.zip)** · [配套模组](dist/RSL-0.1.0-v1.4-preview.1/mods/rsl-fabric-0.1.0.jar) · [从零上手](docs/guide.md) · [接入 MCP](docs/mcp.md) · [跑一台 16 位机器](docs/v14.md)

[打开 R16 实测档案](https://github.com/gugugugg/RSL/releases/download/v1.4-preview.1/RSL-v1.4-preview.1-R16-sample.rsproj) · [离线复判步骤](docs/v14.md#直接重开-r16-实测档案) · [下载复现材料](https://github.com/gugugugg/RSL/releases/download/v1.4-preview.1/RSL-v1.4-preview.1-evidence.zip)

[v1.4 总体设计](RSL-总体设计方案-v1.4.md) · [接口与判例](RSL-v1.4-接口与验收.md) · [开发与实测](RSL-v1.4-开发与实测.md) · [复现材料](evidence/wide-v14/README.md)

[稳定版 v1.3](dist/RSL-0.1.0-v1.3.zip) · [v1.3 使用与迁移](docs/v13.md) · [v1.3 验收结果](evidence/v1.3/README.md)

本版支持 Minecraft Java 26.4.1、Fabric Loader 0.20.1、Fabric API 0.170.0+26.4.1、Java 25。模组版本为 0.1.0，支持 `rsl-1.0-draft.2`、`rsl-1.0-draft.3` 和 `rsl-1.0-draft.4`。工具包有 19 个工程、54 张标准库卡片、两份带观测的蓝图和一份可以迁移的已修复工程。新仿真使用[本机 Minecraft 引擎](docs/engine.md)，游戏本体需自行准备。

## 从 16 位机器开始

解压后在工具包目录运行下列命令。第一步只需 Java 25，可以查看每一拍的输入、寄存器值与检查结果。第二步生成实体蓝图。启动独立世界、读取实测时序和换程序的步骤见[使用指南](docs/v14.md)。

```powershell
.\rsl.bat logic-preview bench.word.Issue --project examples/logic-lab --json
.\rsl.bat compile --project examples/logic-lab --test bench.word.Issue --json
```

[完整 R16 处理器](evidence/wide-v14/r16/README.md)另有 256 个可替换的程序字、16 个数据字和 29 条指令。预演验证逻辑行为，实体安装后的输入到达、接收沿、输出灯和时序由原版实测。

## 接入外部客户端

把标准输入输出连接的工作目录指向解压后的工具包，命令用 `rsl.bat mcp`。需要可执行文件参数的客户端可以按[完整连接示例](docs/mcp.md)直接启动 Java。客户端自行决定如何编写源码和使用工具。RSL 不要求模型地址、账号或密钥。游戏内保留世界投影、选格定位和施工操作，无内置操作面板。

1. 用 `tools/list` 查看 55 个工具和参数。调用 `project_inspect`，传入 `{"project":"examples/twin"}`，查看工程入口和测试。
2. 对 `Timing` 调用 `design_check` 与 `design_compile`。保留返回的 `candidateId` 和 `specId`，后续按编号选择机器和验收。
3. 用 `sim_run` 启动一次新试验，通过 `job_status` 和 `job_result` 取回结果。读已有记录时直接指定 `report`。
4. 用 `design_diagnose` 查故障来源，`design_repair_preview` 看具体格子。提交时带回 `rootJobId` 与 `lastPreview.proposalId`。对已有具体改动，可直接用 `design_patch_preview` 与 `design_patch`。

**快速定位**　新运行用 `job_result(view="summary")` 查看一次提交，用 `design_diagnose(view="explain")` 查看指定失败、指标、条件或缺口，用 `trace_read(view="evidence")` 取回当时的原始记录。[直接读随包失败记录](docs/v13.md)只需 Java 25。想试 `portOffset` 的有向距离和自动接线，打开 [隔水传信](examples/berth/README.md)。

## 先读一次真实修复

[双路延时线](examples/twin/src/twin.rsl)共 16 格。两路都要求在第 8 游戏刻上升，原机 B 路到第 10 刻才有信号。沿着 B 路追到上游中继器，把 `b.tail` 从 3rt 调到 2rt，复测时两路一起在第 8 刻上升。[四次独立实测](evidence/phase8-v12/portable/verification.json)还保留了更改规格和篡改结论的对照。

[客户端实测截图](evidence/phase8-v12/operators/records/projection/projection-upstream.png)中的上游中继器位于 `(2,81,2)`。查看 [MCP 返回的位置与源文件](evidence/phase8-v12/operators/records/projection/verification.json)可核对同一候选。

在工具包根目录执行以下命令即可复判已有观测、查看两份蓝图的差异。无需启动游戏。

```powershell
.\rsl.bat test --blueprint preview/twin-pass.rsbp --report preview/twin-pass.rsbp.files/report.json
.\rsl.bat diff preview/twin-fail.rsbp preview/twin-pass.rsbp --json
.\scripts\Test-Portable.ps1 -ReplayOnly
```

| 想做的事 | 从这里开始 |
|---|---|
| 写机器、元件、环境和测试 | [语言教程](docs/language.md) · [测试体示例](examples/validation/README.md) |
| 读接口和调用参数 | [MCP 工作流](docs/mcp.md) · [工具说明](docs/tools.md) · [程序接口](docs/sdk.md) |
| 对比规格与时序 | [验收复核](docs/review.md) · [时序和观测](docs/timing.md) · [固定日程与反馈策略](docs/stage2.md) |
| 投影、核对材料和施工 | [建造说明](docs/build.md) · [原版独立运行](docs/vanilla.md) |
| 交换工程与结构 | [本地库、候选与交换格式](docs/packages.md) |
| 检查物流和环境 | [农场与产量](docs/farm.md) · [回放与分支](docs/history.md) |

## 从源码构建

在工程根目录使用 PowerShell 7.2 及以上版本。下列命令使用已有的开发缓存，输出写进新目录。打包使用[本阶段目标档案](evidence/phase8-v12/space/catalog/profile.json)和[随附的原生记录](evidence/phase8-v12/portable)。原有证据按各自保存的档案与语义修订查询。

```powershell
.\gradlew.bat --offline build :rsl-tools:installDist
.\rsl.bat compile --project examples/twin --test Timing --json
$target = ".lab/kit-$([guid]::NewGuid().ToString('N'))"
.\scripts\New-Distribution.ps1 -Destination $target -Archive
```

## 原型与设计留档

- [v1.2 第八阶段](dist/RSL-0.1.0-v1.2-stage8.zip) · [v1.2 设计](RSL-总体设计方案-v1.2.md) · [开发任务](RSL-v1.2-开发任务清单.md)
- [第三至第八阶段开发与复核](RSL-v1.2-第三至第八阶段开发与复核.md) · [86 项任务](evidence/phase8-v12/任务复核.md) · [253 条设计要求](evidence/phase8-v12/条款对照.md) · [源码快照](evidence/phase8-v12/源码快照.zip) · [复核材料](evidence/phase8-v12/复核材料.zip) · [机器可读结果](evidence/phase8-v12/verification.json)

- [第二阶段工具包](dist/RSL-0.1.0-v1.2-stage2.zip) · [第二阶段开发与复核](RSL-v1.2-第二阶段开发与复核.md) · [复测记录](evidence/phase2-v12/复核浏览.html)
- [第一阶段工具包](dist/RSL-0.1.0-v1.2-stage1.zip) · [参数化阵列](docs/stage1.md) · [前端与校准复核](RSL-v1.2-第一阶段开发与复核.md) · [旧版波形与条款](evidence/phase1-v12/复核浏览.html)
- [交互实测报告](evidence/prototype.html) 可离线查看。拖动时间轴，切换两处串扰或三个世界种子。
- [结论、限制和下一步](技术原型实测.md) 列出实验口径、反例和实现取舍。
- [原始证据包](evidence/prototype.zip) 包含逐刻观测、快照、候选、改线差异和压测数据。[独立复核结果](evidence/verification.json) 可直接供程序读取。[前一轮刷怪记录](evidence/spawning-first.zip) 单独保留用于同条件对照。
- [旧工具包](dist/RSL-0.1.0.zip) · [七阶段验收](阶段验收记录.md) · [原 94 项任务](RSL-首版开发任务清单.md) · [v1.2 开发前差距](RSL-v1.2-实现差距报告.md)
- [总体设计 v1.1](RSL-总体设计方案.md) 与 [历史共识](设计共识与待定问题.md) 保持原样。

### 复现早期技术原型

在 Windows 项目根目录运行 PowerShell 7.2 或更高版本。使用 JDK 25，脚本会查找 `JAVA_HOME` 和默认的 Eclipse Adoptium 安装目录。也可以传入 `-JavaHome` 指定路径。只改动脚本进程的环境变量。

```powershell
# 读取交付包并重新判定，不启动游戏
pwsh -File .\scripts\Run-Prototypes.ps1 -VerifyOnly

# 从头生成布局并在隔离测试世界重新运行
pwsh -File .\scripts\Run-Prototypes.ps1
```

已缓存依赖时可加 `-Offline` 让 Gradle 离线构建。首次构建需要下载 Gradle、Java 库和游戏开发依赖。完整复现需要能启动图形客户端的环境。自动测试会启动隐藏的 Minecraft 客户端，关闭该测试实例的声音，跳过资源包下载。加载原版逻辑和内置资源即可进行本批测试。

每次执行生成独立批次。`.lab/<批次>/results` 保存数据，`.lab/<批次>/logs` 保存控制台日志，`.lab/runs/<批次>` 保存隔离游戏目录。脚本不读取玩家存档。完整复现会额外生成 `prototype.zip` 和 `prototype.html`，复核模式会重新生成报告。`-Archive` 可给复核模式指定其他完整证据包。若脚本中止，检查对应的步骤日志，已完成的数据保留。

自然生成实验与复核器共用 [gradle.properties](gradle.properties) 中的 `rslRounds` 和 `rslWindow`。交付批次固定为种子 1 至 3，每组连续 600 个游戏刻。只复核旧记录时应沿用该批次的设置。删减种子或缩短观察窗口会使复核失败。

## 实现入口

| 模块 | 当前内容 |
|---|---|
| [rsl-core](rsl-core/src/main/java/dev/rsl) | 目标档案、空间变换、可独立读取的蓝图与运行计划 |
| [rsl-compiler](rsl-compiler/src/main/java/dev/rsl) | 语法与类型、六体展开、逻辑综合、[三维布线](rsl-compiler/ROUTING.md)与格式交换 |
| [rsl-sim](rsl-sim/src/main/java/dev/rsl) | 对原始轨迹重新判定、回放和分支检查、物品及农场统计 |
| [rsl-fabric](rsl-fabric/src/main/java/dev/rsl) | 施工、隔离世界与原生测试，以及[客户端的世界投影和选格定位](rsl-fabric/src/client/java/dev/rsl/client) |
| [rsl-tools](rsl-tools/src/main/java/dev/rsl) | CLI、Java、MCP、[Python SDK](sdk/python/rsl.py) 共用的操作与任务调度 |
| [scripts](scripts) | 引擎准备、打包、复验和证据归档 |

## 工具链

本批使用 [Minecraft Java Edition 26.4.1](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-4-1)、Temurin 25.0.2、Fabric Loader 0.20.1、Fabric API 0.170.0+26.4.1、Loom 1.19.7、Gradle Wrapper 9.8.2。版本锁定见 [gradle.properties](gradle.properties) 和 [Wrapper 配置](gradle/wrapper/gradle-wrapper.properties)。测试入口使用 [Fabric GameTest 与客户端自动测试](https://docs.fabricmc.net/develop/automatic-testing)。

游戏测试框架完成运行只表示测量过程执行成功。`array16` 和 `alternate16` 在指定干扰下应该被判为 `FAIL`，随后对应的修订版必须通过。以 `verification.json` 和原始记录中的候选判定为准。
