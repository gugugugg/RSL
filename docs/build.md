# 在世界中建造 RSL 候选

将已选的 `.rsbp` 和配套的同名 `.rsbp.files` 目录复制到服务端的 `config/rsl`。需要看投影的客户端也将同一候选放入自己的 `config/rsl`。单人世界共用该目录。命令用当前玩家身份执行，坐标使用目标维度内的整数格位。

## 用准星逐区对齐

用 `/rsl list` 查看本地文件。下面用一个名为 `twin.rsbp` 的单分区候选演示。准星先对准要放置锚点的支撑面。输入 `/rsl aim` 后，锚点会落在该面的相邻格。

```text
/rsl load twin.rsbp
/rsl info
/rsl aim
/rsl orient +Y +X none
/rsl nudge 0 0 1
/rsl lock
/rsl deploy assist
```

查看概览时先核对候选号、范围、维度、依赖、端口、初装和测试名称。同一设计可以有多条布线。运行时使用的玩家物资、注入物和快照单独保存在试验记录里。缺少方块时仍会显示带问号的轮廓，须补齐依赖才能施工。若看到 `RECOMPILE_REQUIRED`，按现场档案另存并重新验证候选。即使数量没有超限，相关物品的堆叠规则改变也会触发重验。

多分区时，进入对应维度后使用 `/rsl part <分区名>`。用 `/rsl aim <锚点名>` 选择具名锚点，或用 `/rsl origin <x> <y> <z>` 指定落点。`orient` 的第三项可选 `X`、`Y`、`Z` 或 `none`。再次执行 `/rsl lock` 可以解锁当前分区。每区锁定后执行一次 `/rsl deploy <模式>` 创建服务端计划。客户端会带上候选号，防止同名文件被替换。

| 要查看的内容 | 客户端操作 |
|---|---|
| 本维度已挂载的分区 | `/rsl parts all`，只看当前分区用 `/rsl parts one` |
| 世界高度与子实例 | `/rsl slice 81` 和 `/rsl isolate b`，保留双路示例的 B 路实例及子件。参数换成 `all` 清除相应筛选 |
| 实物和预期的区别 | `/rsl refresh` 读回各页，`/rsl differences` 切换只看差异。灰色匹配、绿色缺失、黄色设置不符、红色占用、紫色未知 |
| 冲突位置和原因 | `/rsl conflict` 轮询已加载页中的冲突。准星对准格后按 K 或输入 `/rsl select` 查看实例局部坐标、世界坐标、设置和源码来源 |

清除、切片或微调投影不移动实物。切换维度时投影只显示当前维度的已挂载分区。重新登录后可用 `/rslbuild status <id>` 重新关联同一候选。

## 从预览到施工

以 `twin.rsbp` 为例，先在客户端加载投影，再请求服务端核对目标位置。

```text
/rsl load twin.rsbp
/rslbuild library
/rslbuild preview twin 10 80 20 survival +Y -X X
/rslbuild plan twin 10 80 20 survival +Y -X X
```

最后三个参数依次是上方、前方和局部镜像轴，省略时采用默认朝向且不镜像。单项用 `-` 表示省略。需要换锚点时，在这三个参数后加根级锚点名如 `@corner`，或给出三个局部整数坐标。默认使用蓝图中该分区的锚点。预览不执行施工。计划返回 `placementId` 与 `planRevision`，以下用 `<id>` 和 `<rev>` 代指实际值。

若不同分区要使用不同落点，坐标可用 `- - -` 占位，并为每个分区给出独立参数。以下例子假定蓝图 `dual.rsbp` 有 `main` 与 `bank` 两个分区和具名锚点 `right`。

```text
/rslbuild preview dual - - - creative main=0,80,0/+Y/+X/- bank=18,80,1/+Y/+Z/X/@right
```

核对无误后把 `preview` 换为 `plan`。输出中的 `deploymentId` 和 `placementId` 指向同一部署。计划记录目标存档、现场档案、原始候选和每个分区的变换。对已有部署执行 `move` 后，记下新的编号再继续操作。

| 操作 | 作用 |
|---|---|
| `/rslbuild status <id>` 或 `next <id>` | 读回现场，显示各类差异数量、缺料和下一步。已加载的同一候选可显示目标、站位和交互面 |
| `/rslbuild diff <id> [page]` | 按页读取可见分区的预期方块、现场状态及来源。页码从 1 开始，每页 64 格 |
| `/rslbuild materials <id> [page]` | 核对正式、临时与初装用料、现有库存、缺料、批量配方和迁移建议 |
| `/rslbuild changes <id> [page]` | 核对变更前后、相依步骤、行程冲突、实体和初装槽。两种清单均每页 6 行 |
| `/rslbuild inspect <id> <step>` | 按步骤查看分区、局部坐标、预期、来源和现场 |
| `/rslbuild move <id> <rev> <part> <x> <y> <z> [up forward mirror]` | 只替换该分区的落点并创建新部署。原部署停止写入，已建内容留在原地 |
| `/rslbuild apply <id> <rev> [count]` | 执行至多 count 个操作。默认 1 个 |
| `/rslbuild resume <id> <rev> [count]` | 补料、移动或中断后，按同一清单重新核对再继续 |
| `/rslbuild undo <id> <rev> [count]` | 按施工记录逆序恢复仍可安全还原的步骤，保留其他玩家的修改 |
| `/rslbuild clear <id> <rev> <step>` | 同意移除某一步对应的当前障碍。已有容器应先迁移物资和容器 |
| `/rslbuild bind <id> <rev> <step> <uuid>` | 将类型和位置匹配的已有实体绑定到一个需求 |
| `/rslbuild refresh <id> <rev>` | 接受新读回的现场作为未完成步骤的基准。清空原先的清除许可 |

`creative` 由单人创造玩家或有游戏管理员权限的创造玩家发起。`assist` 只提示下一步，实际放置后执行 `next` 更新差异。`survival` 使用玩家可达的可见支撑面和背包物品进行游戏交互。缺料时先补料，没有可见面时先移动。不能通过物品操作取得的状态需另行处理。生存模式引入实体后用 `bind` 绑定。撤销时按游戏挖掘进度拆除，掉落物保留在现场。

未定义格不会被写入。明确空气位需批准清除，预留格不得被占用。出现 `MIGRATE` 时，依次核对容器、槽位、组件、数量和建议去向，先移走多余物品。`NEEDS_SPACE` 表示背包没有足够空槽。保留槽改变会单列差异。预装漏斗须先锁定，再装入过滤物。遇到 `BIND_REQUIRED` 时从 `inspect` 的 `unbound` 中核对实体 UUID，再由所有者绑定。一个实体只能满足一项需求。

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

流体、活塞等风险步骤会提示 `REHEARSE`。先创建计划并停止服务器，再复制存档。以下 PowerShell 命令从交付包根目录运行，使用 JDK 25。替换示例路径，目标目录使用新的隔离服务器工作目录。

```powershell
$sandbox = 'F:\RslLab\rehearsal-01'
New-Item -ItemType Directory -Path $sandbox
@{ kind = 'copy'; source = 'F:\RslLab\server\world' } |
    ConvertTo-Json | Set-Content -Encoding utf8 "$sandbox\source.json"
java -cp 'tools/lib/*' dev.rsl.history.WorldCopy "$sandbox\source.json" "$sandbox\world" "$sandbox\world.json"
```

在隔离目录安装同一版本的 Fabric 服务端、模组和配置，并使用副本 `world`。只给这个进程增加两个 JVM 参数 `-Drsl.rehearsal=true` 和 `-Drsl.world=F:\RslLab\rehearsal-01\world.json`。保持原有部署、玩家、物资与批次。跨维时记录每批所在维度、顺序和数量。使用 `status` 等待副本观察完成。若出现 `FLUID_LEAK` 或 `EARLY_EXTENSION`，先按回执中的步骤和位置处理泄漏或早动，再从新的停服副本演练。

只有全部目标稳定读回、结果为 `VERIFIED` 时，才将隔离目录中的 `config/rsl/rehearsals/<id>.json` 复制到原服务器同一相对路径。在原服照原修订和原批次执行。变更落点、清单、供料或操作顺序须重新演练。由部署所有者完成最后一次全范围核对。

存档下 `rsl/build/<id>` 保存候选、计划和 `ledger`。每步先写入意图与前态，执行后保存现场和库存读回。恢复时，已完成且结算一致的步骤跳过，现场与库存仍符合前态的步骤重新校验后才执行。仅扣料、仅放置或证据冲突时返回 `RECONCILE`。保留原记录并核对实际方块、容器和经手玩家背包。修复到经确认的前态或目标状态后，由原经手玩家使用同一修订续建。

原经手玩家用 `status` 读取未决操作的序号、世界现状和库存。核实后执行 `/rslbuild settle <id> <rev> <序号> <处理>`，完成后再 `resume`。

| 已核实的现状 | 处理 |
|---|---|
| `DEBITED_ONLY`，物资已扣，方块未放 | `place` 只补放 |
| `PLACED_ONLY`，方块已放，物资未扣 | `debit` 只补扣 |
| `COMPLETE` 或 `NOT_EXECUTED`，两边一致 | `confirm` 核实已有状态 |
| `CONFLICT`，存在第三方改动 | 先查明改动并由经手人恢复至可核实的状态，再次查询。未解决时保留占用 |

## 保存交付读数和现场重测

静态结构、初装、启动和功能分别列项。`PART_COMPLETE` 表示当前可见范围已完成。`COMPLETE` 表示全范围结构及初装已读回。启动和功能需要另做测量。以下示例假定步骤 2 是拉杆，步骤 1 是相邻的受电方块。

```text
/rslbuild verify <id> <rev> startup 2 powered true initial-switch
/rslbuild verify <id> <rev> function 1 signal 15 input-high
/rslbuild status <id>
```

最后一项是本次输入条件的标识。`signal` 测量相邻方块送来的最强信号，也可指定目标方块实际具有的属性。观测记录保存步骤、位置、档案、玩家、游戏刻、预期、实测和源码。现场档案改变时，原来的测量仍保存在交付报告的 `priorProfileReadings`，新档案的启动和功能会等到重新测量后再显示结果。

跨维传送门使用 `/rslbuild watch <id> <rev>` 后再让物体通过，执行 `/rslbuild links <id>` 分别检查配对和到达。

持有本地停服存档权限并需要在部署坐标上重跑测试时，保留原候选，在存档外生成独立部署视图。以下示例假定已用 `examples/relay` 的候选建好并点亮两端传送门。把该工程复制到 `F:\RslLab\relay`，在副本的 `src/relay.rsl` 末尾追加下列试验。这里的初始挂载用于定义测试。生成视图时会换成施工存档及实际部署坐标。

```rsl
environment DeploymentSite {
    world = empty(mc.overworld)
    mount[sender] = Pos(8,90,8)
    mount[receiver] = Pos(1,90,1)
    chunks = loaded
}
testbench DeployTransfer for Relay() in DeploymentSite() {
    timeline {
        wait 6gt
        inject stack(mc.amethyst_shard,7) into dut.sender[1,1,1] as cargo
        wait 18gt
        expect entityCount(dut.receiver[1..=2,1..=3,1],mc.item) >= 1
    }
}
```

```text
rsl deployment-view Relay.rsbp --world F:\RslLab\server\world --deployment-id <id> --plan-revision <rev> --project F:\RslLab\relay --test demo.relay.DeployTransfer --out F:\RslLab\trial\Relay.rsbp
rsl test --blueprint F:\RslLab\trial\Relay.rsbp --results F:\RslLab\trial\runs
```

也可用 `--spec` 指定已有规格。保留输出旁的 `.rsbp.files` 目录，里面包含来源部署、映射、档案与冻结规格。执行时在新副本中使用该映射，原有存档、候选和报告均保留。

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

## 验收范围

[施工复核步骤与记录](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/evidence/phase8-v12/construction/README.md) 分列客户端投影、两名测试玩家的生存交互、分区授权、断线重连、重启对账、停服副本演练和移除模组后的原版操作。客户端与多人操作均由自动化输入完成。半加器和计数器使用实际施工保存的区块。含自定义方块或物品的机器须保留提供它们的模组和数据包。
