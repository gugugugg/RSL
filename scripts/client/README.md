# 隔离客户端复测

在项目根目录运行，准备好 JDK 25、离线 Gradle 依赖和本机游戏资源。每轮使用新的运行号。

```powershell
.\scripts\client\Run-Preview.ps1 -Id preview01
```

脚本在 `.lab/client-preview` 创建独立测试世界和资源索引，默认读取 `scripts/fixtures/twin-fail/candidate.rsbp`。结果写入 `.lab/client-preview/results/preview01`，包含世界截图、`projection.json`、`runtime.json` 与 `client.log`。同目录有 `repaired.rsbp` 时还会加载第二份蓝图并记录它的候选编号。

`-InputPath` 和 `-Results` 接受相对项目根目录的路径或绝对路径。用 `-JavaHome` 指定 JDK 25。用 `-ModJar` 让 Fabric Loader 加载指定发行模组，并从类路径排除项目客户端和核心模块的构建输出。

```powershell
# 将路径改为本机解压后的工具包根目录
$release = 'dist/RSL-0.1.0-v1.4-preview.1'
.\scripts\client\Run-Preview.ps1 -Id release01 `
    -InputPath "$release/preview/twin-fail.rsbp" `
    -ModJar "$release/mods/rsl-fabric-0.1.0.jar"
```

加 `-BuildReview` 可在隔离世界核对双分区计划、锚点、旋转、镜像、锁定、微调、现场差异和切片。加 `-CrossReview` 可核对主世界与下界之间的分区过滤。

## 在游戏世界中检查投影

- `/rsl list` 列出 `config/rsl` 中的候选，`/rsl load <文件名>` 加载一份。按 O 切换下一份。
- `/rsl aim` 将锚点对齐准星指向的支撑面，也可以用 `/rsl origin <x> <y> <z>` 指定世界格。用 `/rsl nudge <dx> <dy> <dz>` 微调位置，`/rsl orient <上> <前> <X|Y|Z|none>` 设置朝向和镜像。
- `/rsl part <名称>` 切换分区。`/rsl parts all` 显示当前维度所有已部署分区，`/rsl parts one` 只显示当前分区。`/rsl lock` 锁定或解锁当前分区的落点与方向。
- 按 K 或执行 `/rsl select` 选中准星所指的投影格，检查坐标、状态和来源。`/rsl slice <世界Y|all>` 设置切片，`/rsl isolate <归属|all>` 隔离元件。`/rsl hide` 与 `/rsl show` 控制投影可见性。
- `/rsl deploy <creative|survival|assist>` 根据投影生成施工计划。`/rsl differences` 查看现场差异，`/rsl refresh` 更新结果，`/rsl conflict` 依次定位冲突。也可用 `/rslbuild diff <部署号> <页码>` 读取指定页。

## 非开发模式复验

先用上面的发行模组命令生成本机 `runtime.json`。在同一个 PowerShell 会话中执行下方命令，`--client` 指向本机已有的 Minecraft 26.4.1 原版客户端 JAR。

```powershell
python -B scripts/client/Run-ProductionProbe.py --id production01 `
    --runtime '.lab/client-preview/results/release01/runtime.json' `
    --release $release --client '.lab/client.jar'
```

脚本复用已缓存的依赖和资源索引，在单独的 `game/mods` 中放入发行模组、Fabric API 和 Client GameTest，通过 Fabric Loader 的 `KnotClient` 入口启动。结果位于 `.lab/production-probe/production01/results/probe`。

复验时将 `projection.json` 中的候选编号与蓝图清单逐一核对，确认选中的世界格为 `(3,81,2)`，并检查 `initial-world.png`、`projection-selected.png` 和 `projection-upstream.png`。若发行目录另有 `preview/twin-pass.rsbp`，还将核对第二份候选及 `projection-repaired.png`。
