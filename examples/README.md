# RSL 示例

第一次读 RSL，先看[双路延时线](twin/src/twin.rsl)。两条线路都用 `Lane`，为什么 B 路会晚两刻？对照 `TwinDelay` 里的 `tail` 和文件末尾的 `Timing` 就能找到原因。

## 先跑一个示例

准备 JDK 25 和 PowerShell 7.2 或更新版本，在包含 `rsl.bat` 的根目录运行命令。

- **使用发布包**　解压 [v1.4 预览版完整工具包](https://github.com/gugugugg/RSL/releases/download/v1.4-preview.1/RSL-0.1.0-v1.4-preview.1.zip)，里面已有命令行工具和全部 19 个示例。
- **使用源码**　首次运行前，联网执行 `.\gradlew.bat :rsl-tools:installDist` 构建命令行工具。

```powershell
# 按 Timing 测试编译双路延时线
.\rsl.bat compile --project examples/twin --test Timing

# 预演 16 位运算，查看每一拍的游标、运算结果和应答信号
$t = .\rsl.bat logic-preview bench.word.Issue --project examples/logic-lab --json | ConvertFrom-Json -AsHashtable
$t.edges | ForEach-Object { $_.outputs }

# 编译史莱姆农场，查看蓝图路径
.\rsl.bat compile --project examples/farm
```

这三组命令都能离线运行。预演时，第 2、3 拍持续按住输入，`cursor` 应停在 1。要测量原版红石的实际延迟或统计农场产量，还需[准备 Minecraft 测试环境](../docs/engine.md)。

## 信号与延时

| 示例源码 | 重点看什么 |
| --- | --- |
| [双路延时线](twin/src/twin.rsl) | 比较末端中继器的 `2rt` 和 `3rt`，找出多出的两个游戏刻。 |
| [多路阵列](bank/src/bank.rsl) | 用 `array` 和循环排出多条线路，再测第一路的延迟。 |
| [替换延时元件](implementation/src/pair.rsl) | 只把 B 路从 `Slow` 换成 `Fast`，再检查两路是否互相干扰。[操作步骤](implementation/README.md) |
| [码头信号灯](quay/src/quay.rsl) | 让仓库和码头共用一种信号灯，分别测试两台机器。[操作步骤](quay/README.md) |

## 空间与接线

| 示例源码 | 重点看什么 |
| --- | --- |
| [旋转与镜像](space/src/space.rsl) | 以门铰链为锚点摆放结构，观察方块朝向与矿车运动方向。 |
| [隔水传信](berth/src/berth.rsl) | 调整两站间距，让编译器自动铺设红石粉。[操作步骤](berth/README.md) |
| [两段串联](cascade/src/cascade.rsl) | 固定左段，允许右段移动，同时限制总延迟。 |
| [16 路交叉布线](crossbar/src/crossbar.rsl) | 分别引出 X、Z 两个方向上各 8 路信号的输入和输出。 |
| [三位总线](wires/src/Crossing.rsl) | 对照正序与倒序接线，逐位指定延迟上限。 |

## 数字电路

| 示例源码 | 重点看什么 |
| --- | --- |
| [半加器与计数器](logic/src/logic.rsl) | 从异或与进位开始，再看四位计数器怎样在时钟上升沿更新。 |
| [16 位运算](logic-lab/src/WordStep.rsl) | 用 `seen` 记住已受理的请求，避免长按时重复执行。[逐拍预演](../docs/v14.md) |
| [R16 处理器](r16/src/R16.rsl) | 对照[指令定义](r16/src/Instructions.rsl)和[测试程序](r16/src/Bench.rsl)，跟踪程序计数器和累加器。[复现步骤](r16/README.md) |

## 物品与农场

| 示例源码 | 重点看什么 |
| --- | --- |
| [物品分类器](sorter/src/sorter.rsl) | 从投料桶沿漏斗向下，找到筛选物品和其余物品各自的出口。 |
| [史莱姆农场](farm/src/farm.rsl) | 从生成平台、魂火营火一路看到收集漏斗和木桶。[产量统计](../docs/farm.md) |
| [刷铁机](ironworks/src/iron.rsl) | `FirstDelivery` 只测一个单元，检查 24,000 个游戏刻后木桶里有没有铁锭。 |
| [跨维度传送](relay/src/relay.rsl) | 用 `PortalLink` 连接主世界的发送端和下界的接收端。 |

## 编写测试

| 示例源码 | 重点看什么 |
| --- | --- |
| [库存、实体与事件顺序](validation/src/validation.rsl) | 对照正确与故意写错的预期，观察数量和事件先后如何影响判定。[预期结果](validation/README.md) |
| [按信号启动](dispatch/src/station.rsl) | 比较等到 `ready` 再启动与固定等待三刻的区别。 |
| [脉冲与静默](retake/src/rack.rsl) | 用[同一组测试](retake/group.json)检查有输入时信号按时到达、无输入时输出保持低电平。 |
