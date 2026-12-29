# 施工与续建验收

所有游戏记录来自隔离的 Minecraft Java 26.4.1 世界。用例按 [施工命令](../../../docs/build.md) 的同一服务端处理器执行。

| 现场 | 操作与实测结果 | 证据 |
|---|---|---|
| 单人创造 | TwinDelay 采用上方 +Y、前方 -X、局部 X 镜像，计划中的 16 格全部写入并在 10 刻后核对。手动替换一处后撤销，其余 15 格还原，第 9 步对应的金块保留 | [命令与回读](client/commands.json)、[施工日志](client/creative.json) |
| 跨维度分区 | 同一部署在主世界和下界的相同坐标分别建箱和木桶，装入 16 个黏液球与 11 个红石粉。镜像移动下界分区后，指引优先定位当地缺失格，旧部署停止写入，原容器保留 | [逐分区实测和复验脚本](multipart/README.md)、[四次现场读回](multipart/summary.json)、[GameTest 结果](multipart/gametest.xml) |
| 单人生存辅助 | 游戏指引返回的世界坐标与当前投影一致。申请自动写入被拒，Fabric 客户端模拟鼠标右键后石头从背包转到目标格 | [执行结果](client/execution.json) |
| 单人生存自动 | 背包只有 1 块石头，建完第一格即缺料。退出并保存，重新打开同一世界后仍缺料。补入 1 块后完成第二格，再次续建改变 0 格 | [退出前](client/before-disconnect.json)、[重新进入后](client/survival.json)、[进程日志节选](client/world-lifecycle.log) |
| 双人施工 | 两个无客户端的 ServerPlayer 共用 2 块石头，分别建一格。重复领取、越权、旧修订、撤权后写入、未加载目标均被拒绝 | [共享库存逐步读回](server/shared.json)、[完整调用](server/commands.json)、[GameTest 结果](server/gametest.xml) |
| 双人连接与重连 | 工人建完第一格后断开，旧会话在断线后和重连后都失效。新连接沿用原 UUID，重新授权后从修订 2 的第二格继续 | [原版入服和离线日志](connections/network.log)、[命令及会话判定](connections/events.json)、[玩家与部署](connections/connections.json) |
| 争用最后一块材料 | 两条请求同时续建同一计划，只改变最后一格。两个不同计划争用同一箱的最后一块石头，一个建成，另一个停在缺料 | [同计划三笔结算](connections/shared.json)、[不同计划现场与账目](connections/competition.json)、[GameTest 结果](connections/gametest.xml) |
| 中断恢复 | 人工预置写前记录和四种现场、库存组合。每例两次续建，未执行的执行一次，完整执行的跳过，单边完成的两例均暂停 | [中断状态与结果](server/recovery.json) |
| 装载与空间 | 箱内已有 8 个黏液球，从玩家背包补到 16。异物、占用预留区和重复绑定盔甲架均被拒绝。临时设施与正式方块分摊同一库存 | [现场对照](server/site.json) |
| 演练 | 未演练的活塞被拒。复制该测试存档两份，第一份按原部署演练并生成回执。第二份载入相同回执后施工。两次都连续检查 20 刻，活塞朝北且未脱落 | [演练](rehearsal/placed.json)、[回执](rehearsal/receipt.json)、[第二份副本](confirmation/placed.json) |
| 生存撤销 | 按原版挖掘流程用铁镐拆除活塞，38 刻后原位为空，地面掉落 1 个活塞，铁镐耐久消耗 1 | [撤销日志](confirmation/dismantled.json) |
| 分页差异与核料 | 同页验证占用、缺失、匹配和中继器状态不同。未加载区块返回未知。两格门只计 1 份材料，配方展开后剩余 3 根木棍并返还 3 个桶 | [方块与配方](extended/site.json)、[未加载目标](extended/commands.json) |
| 外部工具 | 通过真实回环连接执行预览、计划、施工和续建。名称相同但候选编号不同的预览和计划都被拒绝。查看权限、不同部署、旧修订、撤销后的会话均不能写入，重新授权后继续 | [mp04 的 17 项调用与授权判定](extended/bridge.json)、[GameTest 结果](extended/gametest.xml) |
| 只读授权与施工提示 | 仅授权查询一个部署时，查询其他部署、预览、规划、施工均被拒。局部锚点 `@corner` 经旋转与镜像后对齐到 (105,120,98)。箱中金锭有空背包槽位建议，施工暂停，物品保留 | [mp06 的 24 项调用与授权判定](scopes/bridge.json)、[锚点和物品](scopes/site.json)、[GameTest 结果](scopes/gametest.xml) |

单人批次为 `client02`，使用现有 TwinDelay 候选及测试生成的石头平台。游戏日志包含客户端等待区块显示超时的警告，截图为全黑，本批只记录指引坐标、实际交互和服务端读回。双人批次 `mp03` 在独立服务端按顺序调用，两个角色有独立身份及背包。故障注入只模拟分开保存时的结果。演练批次 `rehearsal01` 和确认批次 `confirm02` 共用 `mp03` 保存的部署。

双人联网批次 `reconnect03` 在隔离 GameTest 服务端用独立的 Netty EmbeddedChannel 进入原版 PLAY 阶段，收发 18 条游戏命令。关闭通道后走原版掉线处理和 Fabric 事件，重连时重新创建玩家对象。两个施工请求从独立的本机回环连接同时发出，服务端主线程依次核验和执行。该用例不涉及账户登录或图形客户端。

加入只读查询授权后重新运行 `reconnect04`，断线后旧授权失效，重连与两次争用结果一致。可查看[复验操作记录](connections/recheck/events.json)、[不同计划的材料结算](connections/recheck/competition.json)和[服务端日志](connections/recheck/network.log)。

复验时使用新的批次名。

```powershell
pwsh -File scripts/Run-World.ps1 -Results .lab/build-dev -Mode construction-mp -Id reconnect-local -Offline -InputPath connections
```
