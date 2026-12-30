# rsl/std 0.1.0

在工程的 `rsl.toml` 中声明依赖。在工程目录运行 `rsl api lock_preview --json` 检查变动，再用 `rsl api lock_update --json` 写入工程锁。

```toml
[dependencies]
"rsl/std" = "0.1.0"
```

以下组件把末级延时设为 3 红石刻，七路线间距为 4 格。首路上升沿预期出现在第 10 游戏刻。

```rsl
module pulse.pier
import std.routing as routes

machine Interlock {
    place routes.SignalArray(lanes = 7, pitch = 4, tail = 3rt) as sweep at (-7, 0, -11)
    expose sweep.firstIn as trigger
    expose sweep.firstOut as response
}
```

| 模块 | 可直接使用的入口 |
|---|---|
| `std.prelude` | `rowOrigin`、`serviceRegion`、`laneOffset`、`footprint`、`repeaterDelay`、`signalAfterDust`、`edgeWindow` |
| `std.logic` | 逻辑门、`Selector`、`HalfAdder`、`Register`、`Counter`、`truthRow` |
| `std.timing` | `Track`、`Lane`、`TwinDelay`、`Cascade` 与可指定挂载原点的 `EdgeBench` |
| `std.routing` | `Array16` 公开十六组输入输出。`SignalArray` 可变路数，公开首路输入输出。另有 `Bend`、`Riser`、`Drop`、`Restore` 和 `routeCost` |
| `std.logistics` 与 `std.sorting` | `SlottedBarrel`、`FilterHopper`、`RailRun`、`Collector`、`HopperChain`、`inventoryDelta`、`SlimeSorter` |
| `std.farm` 与 `std.portal` | 生成、收集和试验平台，`CollectionBench`、`observationTicks`、`meetsYield`，跨维度 `PortalSender`、`PortalReceiver`、`Relay` |
| `std.build` | `supportMaterial`、`SupportRow`、`DoorBay`、`MirroredEntry`、`ServiceWalk` 与活塞行程 `Actuator` |

平行红石粉线之间至少留一格空隙，`SignalArray` 的 `pitch` 取 2 或更大。需要分别绑定每条并行线时，可用 `array(lanes, timing.Lane(tail = delay))` 生成实例，并按 `laneOffset(i, pitch)` 放置。

检索时用 `entry`、`tier`、`package`、`category`、`interfaces`、`orientationSupported` 或体积和延时上限筛选。卡片的几何和材料对应卡片列出的参数。用 `profileId`、`orientation`、`parameters`、`environment` 和 `specId` 查看验证覆盖。结果中的 `coverageReview.matching` 保留命中的原始记录，`STATIC_OK` 表示静态构建通过，`MIXED` 表示不同判据下有不同结果，`UNVERIFIED` 表示所选范围没有命中记录。
