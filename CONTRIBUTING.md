# 参与 RSL 开发

[文档](docs/README.md) · [示例工程](examples/README.md) · [版本设计与实测档案](docs/design/README.md)

## 本地构建

只想编译当前版本时，可以用浅克隆跳过历史发行包和实验记录。

```powershell
git clone --depth 1 https://github.com/gugugugg/RSL.git
Set-Location RSL
```

安装 JDK 25 和 PowerShell 7.2 或更新版本。以下命令在 Windows 上从仓库根目录运行。项目自带 Gradle Wrapper，首次构建需要联网下载依赖。已有完整缓存时可在 Gradle 命令中加 `--offline`。

```powershell
.\gradlew.bat build :rsl-tools:installDist
.\rsl.bat compile --project examples/twin --test Timing --json
```

第二条命令应返回 `STATIC_OK`，生成 16 格的双路延时线。运行原版试验还需[准备本机引擎](docs/engine.md)。Minecraft、Fabric 和 Loom 版本见 [gradle.properties](gradle.properties)。

## 从哪里改起

| 要改动的行为 | 代码入口 |
| --- | --- |
| 语法、类型、参数展开、逻辑综合和自动布线 | [rsl-compiler](rsl-compiler/src/main/java/dev/rsl) |
| 蓝图、坐标变换、验收条件和运行计划 | [rsl-core](rsl-core/src/main/java/dev/rsl) |
| 从观测中判定时序、复盘运行、统计农场产量 | [rsl-sim](rsl-sim/src/main/java/dev/rsl) |
| 预检已编译的电路 | [预检日程与读数](rsl-sim/src/main/java/dev/rsl/sim/CircuitPreview.java) · [可选组件](scripts/circuit) · [安装与实测](docs/circuit-preview.md) |
| Minecraft 世界操作、实体与物品采样 | [rsl-fabric 服务端](rsl-fabric/src/main/java/dev/rsl) |
| 世界投影、选格和施工 | [rsl-fabric 客户端](rsl-fabric/src/client/java/dev/rsl/client) |
| 命令行、MCP 服务和任务调度 | [rsl-tools](rsl-tools/src/main/java/dev/rsl) · [Python SDK](sdk/python/rsl.py) |
| 标准元件和可运行工程 | [标准库](library/official/rsl) · [示例](examples/README.md) |

## 验证修改

优先用出现问题的实际工程验证。改了编译器，可以换一组参数或换一个工程，再检查生成的方块和端口。改了原版行为，请记录 Minecraft 版本、测试入口和实际观测。静态编译、逻辑预演、离线复判和在新世界实测分别能说明什么，见[验证方式](docs/README.md#选择验证方式)。

### 检查发行包

构建完成后，下面的命令将工具包和 ZIP 写到新目录，再从包里的观测重新判定修复结果。无需启动 Minecraft。

```powershell
$kit = Join-Path $PWD ".lab/kit-$([guid]::NewGuid())"
.\scripts\New-Distribution.ps1 -Destination $kit -Archive
& "$kit/scripts/Test-Portable.ps1" -ReplayOnly -Destination "$kit-replay"
```

若改动了打包、CLI、MCP 或 SDK，可在未执行过其他命令的工具包上运行下面的完整检查。脚本需要 Python 3.10 或更新版本，会读取包清单、对照两份观测、枚举 MCP 工具并编译所有示例。R16 超过 140 万格，完整检查比单个示例占用更多内存和磁盘空间。

```powershell
python -B scripts/verify_release.py $kit "$kit-review"
```

[打包脚本](scripts/New-Distribution.ps1)从 `examples/` 读取示例，用 [fixtures](scripts/fixtures) 中的双路延时线数据生成可离线复判的预览。历代发行文件和大型实验保存在[版本档案](docs/design/README.md)，构建当前源码无需下载这些目录。

## 报告问题与提交修改

[提交问题](https://github.com/gugugugg/RSL/issues/new/choose)时，请附工具包版本或提交号、最小 RSL 工程、复现命令和预期结果。若问题只在特定时刻出现，请标明端口和游戏刻。分享报告前请去掉个人目录和私有世界信息。

提交修改时请说明用户会观察到什么变化、用什么命令验证过。将改动集中在相关源码、示例和文档中。构建产物、临时存档和整批实验记录留在本地。
