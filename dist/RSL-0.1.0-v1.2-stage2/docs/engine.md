# 准备本机离线引擎

离线引擎供 RSL 发行包在单独的 GameTest 世界里运行实机验证。以下命令在解压后的 RSL 目录中用 PowerShell 7.2 或更高版本执行。准备本机 Java 25，按已有文件选择一种方式生成依赖目录。将示例中的路径换成本机路径，目标应为发行目录外的新目录或空目录。

## 已有 Minecraft 服务端和 Fabric

准备本机已有的 Minecraft Java 26.4.1 原版完整服务端 JAR，保留其中的 `META-INF/versions` 和 `META-INF/libraries`。将 `-FabricHome` 指向本机存放以下依赖的目录。脚本会查看该目录顶层及其 `libraries`、`.fabric/libraries`、`mods` 子目录。

| 依赖 | 对应版本 |
|---|---|
| Fabric Loader | `0.20.1` |
| ASM、ASM Analysis、ASM Commons、ASM Tree、ASM Util | `9.10.1` |
| Sponge Mixin | `0.17.5+mixin.0.8.7` |
| Fabric API | `0.170.0+26.4.1` |
| Fabric Game Test API v1 | `4.0.56+d014d2f6ed` |

```powershell
./scripts/engine/Export-Engine.ps1 -ServerJar 'F:\MC\server.jar' -FabricHome 'F:\MC' -Destination 'F:\RSL-local\engine'
```

省略 `-FabricHome` 时使用服务端 JAR 的上级目录。Fabric 各项应为独立 JAR，特别注意 Game Test API。若只有 Fabric 启动器，或文件已改名，可在单独目录中按[完整文件清单](../scripts/engine/engine-26.4.1.json)整理已有的九个 Fabric 相关 JAR，再将 `-FabricHome` 指向该目录。脚本从完整服务端 JAR 读取服务器核心和 41 个游戏依赖，不启动已有服务器。

## 已有本机 Loom 和 Gradle 缓存

```powershell
./scripts/engine/Export-Engine.ps1 -Destination 'F:\RSL-local\engine'
```

脚本只读取本机已有的缓存，无须启动 Gradle。默认采用 `GRADLE_USER_HOME`，未设置时使用当前用户的 `.gradle`。可加 `-GradleHome 'F:\本机缓存目录'` 指到包含 `caches` 的目录。导出会忽略旧的 `RSL_ENGINE_HOME`。单独检查缓存时使用 `./scripts/Prepare-Engine.ps1 -EngineHome ''`，只对本次调用略过该环境变量。

## 检查并运行

两种方式都会在目标目录生成 51 个依赖 JAR 和 `engine.json`。运行时从当前发行包的 `mods` 读取 RSL 模组，从本机选择 Java。PowerShell 的下列设置只作用于当前会话及其子进程。

```powershell
$env:RSL_ENGINE_HOME = 'F:\RSL-local\engine'
./scripts/engine/Test-Engine.ps1
./scripts/Prepare-Engine.ps1
./scripts/Run-World.ps1 -Results 'F:\RSL-local\results' -Mode profile -Id first-profile -Offline
```

如需明确指定 Java，可给检查和运行命令添加 `-JavaHome 'F:\Java\jdk-25'`，或将当前会话的 `JAVA_HOME` 指向 Java 25。检查脚本读取清单、文件大小、JAR 目录、服务端和 Fabric 入口以及模组描述。看到 `PASS` 后，再用上面的 `profile` 命令运行隔离服务端。完成后在 `results/first-profile` 查看 `execution.json`、`gametest.xml` 和 `profile.json`。复验时换一个运行号。

引擎依赖目录可以只读。运行记录、世界和临时文件写入 `-Results` 指定的独立目录。换电脑时，使用那台电脑上已有的服务端和 Fabric 文件重复准备，或将 `RSL_ENGINE_HOME` 指向该机已准备好的兼容目录。RSL 发行包只携带引擎脚本和文件清单，游戏与 Fabric 依赖留在各自的电脑上。
