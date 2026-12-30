# 从源码构建与复现实验

[返回 RSL](../README.md) · [工具包上手](../docs/guide.md) · [引擎配置](../docs/engine.md) · [原版运行](../docs/vanilla.md)

仓库的 `master` 分支跟随预览版开发。要复现某次发布，请先选对应的源码标签。两个版本的 Fabric 模组都使用版本号 `0.1.0`，建议把工具包和模组放在各自的目录。

| 版本 | 设计 | 实现与验收 |
| --- | --- | --- |
| [v1.3](https://github.com/gugugugg/RSL/tree/v1.3) | [总体设计](../RSL-总体设计方案-v1.3.md) · [接口与判例](../RSL-v1.3-接口与验收.md) | [设计复核](../RSL-v1.3-设计复核.md) · [21 项验收](../evidence/v1.3/README.md) · [基线摘录](../evidence/design-v13/基线摘录.json) |
| [v1.4-preview.1](https://github.com/gugugugg/RSL/tree/v1.4-preview.1) | [总体设计](../RSL-总体设计方案-v1.4.md) · [接口与判例](../RSL-v1.4-接口与验收.md) | [开发与实测](../RSL-v1.4-开发与实测.md) · [复现材料](../evidence/wide-v14/README.md) · [R16 处理器](../evidence/wide-v14/r16/README.md) |

## 从源码构建

在仓库根目录使用 JDK 25 和 PowerShell 7.2 或更新版本。首次构建需要联网下载游戏开发依赖。已有缓存时可在 Gradle 命令加上 `--offline`。输出写进新目录。打包使用[本阶段目标档案](../evidence/phase8-v12/space/catalog/profile.json)和[随附的原生记录](../evidence/phase8-v12/portable)。原有证据按各自保存的档案与语义修订查询。

```powershell
.\gradlew.bat build :rsl-tools:installDist
.\rsl.bat compile --project examples/twin --test Timing --json
$target = ".lab/kit-$([guid]::NewGuid().ToString('N'))"
.\scripts\New-Distribution.ps1 -Destination $target -Archive
```

## 实现入口

| 模块 | 当前内容 |
|---|---|
| [rsl-core](../rsl-core/src/main/java/dev/rsl) | 目标档案、空间变换、可独立读取的蓝图与运行计划 |
| [rsl-compiler](../rsl-compiler/src/main/java/dev/rsl) | 语法与类型、六体展开、逻辑综合、[三维布线](../rsl-compiler/ROUTING.md)与格式交换 |
| [rsl-sim](../rsl-sim/src/main/java/dev/rsl) | 对原始轨迹重新判定、回放和分支检查、物品及农场统计 |
| [rsl-fabric](../rsl-fabric/src/main/java/dev/rsl) | 施工、隔离世界与原生测试，以及[客户端的世界投影和选格定位](../rsl-fabric/src/client/java/dev/rsl/client) |
| [rsl-tools](../rsl-tools/src/main/java/dev/rsl) | CLI、Java、MCP、[Python SDK](../sdk/python/rsl.py) 共用的操作与任务调度 |
| [scripts](../scripts) | 引擎准备、打包、复验和证据归档 |

## 工具链

本批使用 [Minecraft Java Edition 26.4.1](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-4-1)、Temurin 25.0.2、Fabric Loader 0.20.1、Fabric API 0.170.0+26.4.1、Loom 1.19.7、Gradle Wrapper 9.8.2。版本锁定见 [gradle.properties](../gradle.properties) 和 [Wrapper 配置](../gradle/wrapper/gradle-wrapper.properties)。测试入口使用 [Fabric GameTest 与客户端自动测试](https://docs.fabricmc.net/develop/automatic-testing)。

游戏测试框架完成运行只表示测量过程执行成功。`array16` 和 `alternate16` 在指定干扰下应该被判为 `FAIL`，随后对应的修订版必须通过。以 `verification.json` 和原始记录中的候选判定为准。

## 原型与设计留档

- [v1.2 第八阶段](../dist/RSL-0.1.0-v1.2-stage8.zip) · [v1.2 设计](../RSL-总体设计方案-v1.2.md) · [开发任务](../RSL-v1.2-开发任务清单.md)
- [第三至第八阶段开发与复核](../RSL-v1.2-第三至第八阶段开发与复核.md) · [86 项任务](../evidence/phase8-v12/任务复核.md) · [253 条设计要求](../evidence/phase8-v12/条款对照.md) · [源码快照](../evidence/phase8-v12/源码快照.zip) · [复核材料](../evidence/phase8-v12/复核材料.zip) · [机器可读结果](../evidence/phase8-v12/verification.json)

- [第二阶段工具包](../dist/RSL-0.1.0-v1.2-stage2.zip) · [第二阶段开发与复核](../RSL-v1.2-第二阶段开发与复核.md) · [复测记录](../evidence/phase2-v12/复核浏览.html)
- [第一阶段工具包](../dist/RSL-0.1.0-v1.2-stage1.zip) · [参数化阵列](../docs/stage1.md) · [前端与校准复核](../RSL-v1.2-第一阶段开发与复核.md) · [旧版波形与条款](../evidence/phase1-v12/复核浏览.html)
- [交互实测报告](../evidence/prototype.html) 可离线查看。拖动时间轴，切换两处串扰或三个世界种子。
- [结论、限制和下一步](../技术原型实测.md) 列出实验口径、反例和实现取舍。
- [原始证据包](../evidence/prototype.zip) 包含逐刻观测、快照、候选、改线差异和压测数据。[独立复核结果](../evidence/verification.json) 可直接供程序读取。[前一轮刷怪记录](../evidence/spawning-first.zip) 单独保留用于同条件对照。
- [旧工具包](../dist/RSL-0.1.0.zip) · [七阶段验收](../阶段验收记录.md) · [原 94 项任务](../RSL-首版开发任务清单.md) · [v1.2 开发前差距](../RSL-v1.2-实现差距报告.md)
- [总体设计 v1.1](../RSL-总体设计方案.md) 与 [历史共识](../设计共识与待定问题.md) 保持原样。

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

自然生成实验与复核器共用 [gradle.properties](../gradle.properties) 中的 `rslRounds` 和 `rslWindow`。交付批次固定为种子 1 至 3，每组连续 600 个游戏刻。只复核旧记录时应沿用该批次的设置。删减种子或缩短观察窗口会使复核失败。
