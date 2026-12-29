# 同一候选跨维度施工

在 Minecraft Java 26.4.1 隔离 GameTest 里，[同一个候选](candidate.json)包含主世界 `surface` 和下界 `lower` 两个分区。一个创造模式服务端玩家先在主世界建立部署，再进入下界刷新现场。原部署 ID 保持不变，修订从 1 变为 2，旧修订返回 `STALE_REVISION`。箱子、木桶和初始物品均由发行包的服务端施工处理器写入。

| 现场 | 世界坐标 | 原生物态 | 槽位与初装 | 差异 |
|---|---|---|---|---|
| 原部署主世界 | (162,78,163) | 单箱朝南，未含水 | 槽 2，黏液球 16 | MATCH |
| 原部署下界 | (162,78,163) | 木桶朝东，关闭 | 槽 8，红石粉 11 | MATCH |
| 移动下界分区并沿局部 X 轴镜像 | (166,78,163) | 木桶朝西，关闭 | 槽 8，红石粉 11 | MATCH |
| 返回主世界 | (162,78,163) | 单箱朝南，未含水 | 槽 2，黏液球 16 | MATCH |

槽位从 0 开始计数。测试逐个检查其余槽位为空，直接读取服务端世界的方块状态和物品栈，再与 `diff`、`status`、`inspect` 三种返回值核对。四次读回都在当前维度得到两项 `MATCH`，另一维度两项仍显示 `UNKNOWN`。每个分区均在当地核对。[完整读回](summary.json)和[逐步命令](commands.json)保存部署 ID、修订、维度、分区、方向和数量。

移动只改变新部署的下界落点，原下界木桶及其物品保留。对旧部署执行 `resume` 得到 `STALE_PLACEMENT`。[原部署](original-ledger.json)结算四项，[新部署](moved-ledger.json)结算两项，两份日志均无未决操作。

## 引导修正前后

`pair02` 使用第九次打包的 0.1.0，放置和装载核对通过。当时尚未断言引导位置，[移动响应](before/commands.json)中的 `next` 指向主世界的未知格，实际缺失的木桶就在玩家所在的下界。`pair03` 使用第十次打包的 0.1.0，增加本维度指引断言。修正后，进入下界调用 `next` 得到当地 (162,78,163)，移动后立即指向当地 (166,78,163)，均为 `lower` 分区的 `MISSING`。

## 复验

[独立测试模组](Multipart.java)只在本次隔离运行中加载，调用发行版的 `BuildMod.execute`。用例在空测试区域设置地面，创建测试玩家并切换维度。查看[测试结果](gametest.xml)中的 `rsl_multipart_test:multipart_containers` 以及[服务端日志节选](launch.log)。另两个条目是原版空测试和 RSL 的 `smoke`。本批验证投影坐标和实际物态。图形客户端的[主世界](../../ui/cross-overworld.png)及[下界](../../ui/cross-nether.png)截图来自另一个候选 `ui-crossdim-fixture`。

用 PowerShell 7.2 以上版本和 JDK 25 执行[复验脚本](Run-Multipart.ps1)。传入解压后的 RSL 发行目录、已经准备好的本地离线引擎，以及全新的输出目录。脚本只在输出目录创建测试模组、世界与记录。

```powershell
./Run-Multipart.ps1 -ReleaseRoot 'F:\RSL-0.1.0' -EngineHome 'F:\RSL-local\engine' -Output 'F:\RSL-local\pair-check'
```
