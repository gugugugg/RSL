# 在世界中建造 RSL 候选

将已选的 `.rsbp` 复制到服务端的 `config/rsl`。需要看投影的客户端也将同一文件放入自己的 `config/rsl`。单人世界共用该目录。命令用当前玩家身份执行，坐标使用目标维度内的整数格位。

## 从预览到施工

以 `twin.rsbp` 为例，先在客户端加载投影，再请求服务端核对目标位置。

```text
/rsl load twin.rsbp
/rslbuild library
/rslbuild preview twin 10 80 20 survival +Y -X X
/rslbuild plan twin 10 80 20 survival +Y -X X
```

最后三个参数依次是上方、前方和局部镜像轴，省略时采用默认朝向且不镜像。单项用 `-` 表示省略。需要换锚点时，在这三个参数后加根级锚点名如 `@corner`，或给出三个局部整数坐标。默认使用蓝图中该分区的锚点。预览不执行施工。计划返回 `placementId` 与 `planRevision`，以下用 `<id>` 和 `<rev>` 代指实际值。

| 操作 | 作用 |
|---|---|
| `/rslbuild status <id>` 或 `next <id>` | 读回现场，显示各类差异数量、缺料和下一步。已加载的同一候选可显示目标、站位和交互面 |
| `/rslbuild diff <id> [page]` | 按页读取可见分区的预期方块、现场状态及来源。页码从 1 开始，每页 64 格 |
| `/rslbuild inspect <id> <step>` | 按步骤查看分区、局部坐标、预期、来源和现场 |
| `/rslbuild move <id> <rev> <part> <x> <y> <z> [up forward mirror]` | 只替换该分区的落点并创建新部署。原部署停止写入，已建内容留在原地 |
| `/rslbuild apply <id> <rev> [count]` | 执行至多 count 个操作。默认 1 个 |
| `/rslbuild resume <id> <rev> [count]` | 补料、移动或中断后，按同一清单重新核对再继续 |
| `/rslbuild undo <id> <rev> [count]` | 按施工记录逆序恢复仍可安全还原的步骤，保留其他玩家的修改 |
| `/rslbuild clear <id> <rev> <step>` | 同意移除某一步对应的当前障碍。已有容器应先迁移物资和容器 |
| `/rslbuild bind <id> <rev> <step> <uuid>` | 将类型和位置匹配的已有实体绑定到一个需求 |
| `/rslbuild refresh <id> <rev>` | 接受新读回的现场作为未完成步骤的基准。清空原先的清除许可 |

`creative` 由单人创造玩家或有游戏管理员权限的创造玩家发起。`assist` 只提示下一步，实际放置后执行 `next` 更新差异。`survival` 使用玩家可达的可见支撑面和背包物品进行游戏交互。缺料时先补料，没有可见面时先移动。不能通过物品操作取得的状态需另行处理。生存模式引入实体后用 `bind` 绑定。撤销时按游戏挖掘进度拆除，掉落物保留在现场。

## 多人和供料

```text
/rslbuild supply <id> <rev> <x> <y> <z>
/rslbuild grant <id> <rev> <player> view main
/rslbuild grant <id> <rev> <player> build main
/rslbuild grant <id> <rev> <player> stock main
/rslbuild claim <id> <rev> <step>
/rslbuild release <id> <rev> <step>
/rslbuild revoke <id> <rev> <player> build main
```

玩家可用在线名字或 UUID。权限分 `view`、`build`、`stock`、`undo`，分区名用 `*` 表示整份部署。施工者优先使用自己的背包，另有 `stock` 授权时可使用已绑定、未锁定且可达的补给箱。使用 `supply <id> <rev> none` 解绑。更改物资来源、绑定、清除许可和刷新现场都会产生新修订，旧操作失效，原有分工及其他玩家授权需更新。已核实的结算保留。

将选用的配方表保存为 `config/rsl/recipes.json` 后再创建计划。材料页将按缺口展开原料，合并余料，按目标档案统计返还容器。

```json
{
  "minecraft:stick": {"yield": 4, "ingredients": {"minecraft:oak_planks": 2}},
  "minecraft:oak_planks": {"yield": 4, "ingredients": {"minecraft:oak_log": 1}}
}
```

## 演练与恢复

流体、活塞等风险步骤会提示 `REHEARSE`。在停服存档的独立副本使用相同模组和配置，为演练进程设置 JVM 参数 `-Drsl.rehearsal=true`，按相同部署和清单施工。读回全部目标吻合后生成 `config/rsl/rehearsals/<id>.json`。将该记录复制回原服务器同目录，正常启动并按原修订执行。只在副本进程开启演练参数。

存档下 `rsl/build/<id>` 保存候选、计划和 `ledger`。每步先写入意图与前态，执行后保存现场和库存读回。恢复时，已完成且结算一致的步骤跳过，现场与库存仍符合前态的步骤重新校验后才执行。仅扣料、仅放置或证据冲突时返回 `RECONCILE`。保留原记录并核对实际方块、容器和经手玩家背包。修复到经确认的前态或目标状态后，由原经手玩家使用同一修订续建。

## 授权本机工具

如只需查询某个部署的当前进度，在游戏中使用 `/rslbuild connect progress query <id>`。该会话只能通过 `build_status` 查看该玩家有权查看的分区。使用 `/rslbuild disconnect progress` 撤回。

玩家在游戏中使用 `/rslbuild connect preview view` 创建查看会话。本机工具读取 `config/rsl/bridge/preview.json`，通过本机回环连接调用预览、创建清单或状态查询。创建清单不改动世界。传入 `candidateId` 时，服务端核对同名蓝图的实际编号。确认预览后，玩家可使用 `/rslbuild connect builder build <id> <rev>` 授予该部署及修订的施工权限。授权沿用当前角色、模式、所在维度和原有物资权限。专用服的工具和授权文件均在服务端主机。

```java
Path preview = Path.of("config/rsl/bridge/preview.json");
var blueprint = BlueprintIO.read(Path.of("config/rsl/twin.rsbp"));
var spec = Json.obj("name", "twin", "candidateId", blueprint.candidateId(), "mode", "survival", "target", new Pos(10,80,20));
var drawing = BuildBridge.call(preview, "projection_preview", spec);
var plan = BuildBridge.call(preview, "build_plan", spec);
var request = Json.obj("placementId", plan.get("placementId"), "planRevision", plan.get("planRevision"), "count", 1);
var progress = BuildBridge.call(preview, "build_status", request);
```

授权施工后，使用 `BuildBridge.call(Path.of("config/rsl/bridge/builder.json"), "build_apply", request)` 执行，或将操作改为 `build_resume` 续建。在独立工具进程或工作线程调用，游戏主线程负责实际操作。授权文件留在本机，不要放入工程、日志或共享目录。使用 `/rslbuild disconnect builder` 和 `/rslbuild disconnect preview` 分别撤回。玩家断开或服务器停止时会话失效。

源码工程的隔离世界验收记录包含生存模式断线重进、双人共享供料、单边中断对账、演练、撤销和外部工具授权。
