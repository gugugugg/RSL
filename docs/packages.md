# 本地工程、标准库和离线交换

## 打开工程

从 [双路延时线](../examples/twin/rsl.toml) 开始。项目清单指定机器入口，测试入口与机器可以在同一个文件。使用仓库的 JDK 25 工具时，下面的 Java 调用在项目根目录工作。

```java
var p = Project.open(Path.of("examples/twin/src/twin.rsl"));
var compiler = new RslCompiler(p.sources(), TargetProfile.read(p.profilePath()), p.lock());
var candidate = compiler.compile(p.entry()).blueprint();
var timing = compiler.scenario("demo.twin.Timing", candidate);
```

`dev.rsl.project.Project.open` 从指定的目录或源文件逐层寻找 `rsl.toml`。它只读文件。声明依赖后，编译需要工程根目录的 `rsl.lock`。首次生成时运行 `rsl.bat api lock_preview --project <工程目录>`，核对来源、版本和传递依赖后，运行 `rsl.bat api lock_update --project <工程目录>`。未声明依赖的旧 `draft.2` 工程可直接打开。`draft.3` 工程即使没有依赖，也要在 `[project]` 中声明完整修订名，随附格式 2 的匹配锁。

源码键使用相对路径和正斜线。工程内读取 `src/`、`tests/` 和 `lib/` 下的 RSL 文件，嵌套包按依赖单独解析。引用库时包含该库源码，库的 `tests/` 目录留在库中。标准库先加载 `std.prelude`，其余模块按导入、清单入口、显式入口、测试台或冻结规格目标及其传递引用加载。

例如，工程用默认根直接锁定 `rsl/std` 后，可以用 `rsl.bat compile std.timing.Lane --project <工程目录>` 选取公开入口，源码无需为此次编译专门增加导入。在本地声明中使用 `timing.Lane()` 仍须在该文件写 `import std.timing`。若清单把标准库根另取名为 `custom`，则用 `custom.std.timing.Lane` 作入口，文件内写 `import custom.std.timing`。依赖中的私有定义不能作为外部入口。

Java 调用方按清单编译可沿用 `p.sources()`。选择其他入口或测试台时，把限定名传给 `p.sources(entry, test)`，可省去未指定的名称。读取冻结规格时传入 `scenario.target()`。计算工程修订时用 `p.revisionSources(units)`，它将本次源码和编辑内容与锁定依赖的完整非测试源码按路径合并。只切换入口不会改变工程修订。

清单里的 `language = "1.0"` 选择语言系列。示例 `twin` 的锁为 `rsl-1.0-draft.2`，`berth` 的清单与锁均为 `rsl-1.0-draft.3`。升级时可用 `lock_preview` 预览，再用 `lock_update` 指定 `out` [创建迁移副本](v13.md#新旧工程)。打开缺少语义修订的旧格式锁时，先检查所有锁项、来源、版本和依赖边。能唯一还原时，`originalLock()` 保留原锁文本，`lockWarnings()` 列出缺项，`lock()` 返回供本次重编使用的新锁。磁盘上的旧锁只有在显式更新时才会被替换。旧蓝图和规格仍沿用各自的历史记录，重新编译的结果不能证明当时使用的语义。不能唯一还原时，先按诊断补齐依赖并核对更新预览。

## 依赖与版本

清单采用 TOML 表、字符串和单行内联表。包名由发布者和包名组成，版本写具体值。示例中 `previous` 是旧版本的别名。

```toml
[dependencies]
"rsl/std" = "0.1.0"
"work/tile" = { version = "2.0.0", source = "project" }
previous = { package = "work/tile", version = "1.0.0", source = "personal" }
```

没有另取别名的包以包名末段为根，例如 `work/tile` 的根为 `tile`。标准库用 `std`。当包名不能作为英文标识符，或两个发布者的包名相同时，用上例的 `previous` 写法分别指定根。根名只在声明该依赖的包内有效。若某库还依赖另一个库，主工程要直接引用后者，须在主工程清单中声明它。

若两个版本都声明模块 `tiles`，分别写 `import tile.tiles as current` 和 `import previous.tiles as old`，之后调用 `current.Tile()` 和 `old.Tile()`。未显式分开的版本冲突显示两条依赖路径。旧工程里的 `import tiles` 现在只查本包，需要补上依赖根。省略 `as` 时用模块末段名来访问公开声明。例如 `import std.logistics` 后写 `logistics.FilterHopper()`。同一锁定包内同模块的声明跨文件共享，导入名只对当前文件生效。重复导入同一锁项可使用不同名字，记录和枚举的类型身份保持一致。

| 来源 | 包根目录 |
|---|---|
| 工程私有 `project` | 工程下的 `lib/<发布者>/<包>/<版本>/` |
| 官方 `official` | 元件库下的 `official/<发布者>/<包>/<版本>/` |
| 个人 `personal` | 元件库下的 `personal/<发布者>/<包>/<版本>/` |
| 候选元件 | 元件库下的 `candidates/<发布者>/<包>/<版本>/`，独立保存 |
| 离线依赖 | 工程下的 `.rsl/packages/<来源>/<发布者>/<包>/<版本>/` |

工具从工程或工作目录向上寻找含 `official` 的 `library`。可用 Java 属性 `rsl.library` 或环境变量 `RSL_LIBRARY` 直接指定库根目录。包根目录放 `rsl.toml` 与 `src/`。同一来源中优先读取离线依赖。清单未指定来源且有多个可选位置时需指明来源。

```toml
[package]
name = "work/tile"
version = "2.0.0"
language = "1.0"

[target]
minecraft = "26.4.1"
```

修改清单后先查 `Project.previewUpdate(root)`。结果包含新旧依赖图、直接变化和受影响的上层包。确认采用时调用 `Project.updateLock(root)`。更新只写 `rsl.lock`，旧候选及原验证记录保留。对受影响的接口重新运行已关联的测试，测试条件发生变化时另存验收规格。

## 查找与复用

[标准库](../library/official/rsl/std/0.1.0/src) 包含双路延时、级联、半加器、计数器、阵列、运输、分类、农场、跨维度和施工结构。[元件卡片](../library/official/rsl/std/0.1.0/cards.json)里的尺寸与材料对应记录的参数。库存填装与方块材料分别列出。覆盖条目中的 `STATIC_OK` 表示在该版本档案下成功编译。实测结果应核对具体候选、参数、朝向、场景和测试规格。

```java
var library = new Library(p);
var filters = Json.obj("minecraft","26.4.1","interfaces", List.of("Signal<Bool>"), "maxVolume",10);
var matches = library.search("延迟", filters, false);
var pair = library.compare(List.of("Lane", "TwinDelay"));
```

检索先按硬条件检查兼容性，再按名称、入口、中文别名、标签和接口排序。外部程序可直接调用 [MCP 的 `library_search`](mcp.md)，再用 `library_compare` 对照入选元件。按下面的形式导入所选元件。

```rsl
module example.line
import std.timing as timing

machine Example {
    place timing.Lane(tail = 2rt) as signalPath at (0, 0, 0)
    expose signalPath.src as inputLine
    expose signalPath.dst as outputLine
}
```

`Library.saveCandidate(card, sources)` 接受含 `id`、`version` 的卡片和相对路径源码。卡片可携带入口、参数、提出方案的来源、失败和复测记录。与工程一起保留依赖锁。常规查找和编译不会选中候选。查看候选时将 `search` 的第三个参数改为 `true`。只有玩家主动提升时调用 `promote(id, version)`，把该版本复制到个人库并记录来源。使用者再在工程里显式声明对应依赖。

使用工具 API 时，`candidate_save` 可绑定已有蓝图和报告。`library_search` 的 `includeCandidates` 可显示候选。`library_promote` 仅在个人副本中将卡片选中的私有入口改为 `pub`，使其他模块能够导入。已保存的蓝图、版本档案、测试、补丁、修复详情、报告与观测随副本保留，`promotion.json` 列出实际携带的文件。新工程导入该包后编译产生自己的候选，原报告可回读。用[验收复核](review.md)区分原记录和新候选的实测。

## 携带蓝图与验收记录

在工具包里操作时，可以用 `pack` 或 `project_export` 选择蓝图和冻结组。`--extras` 接收一个 JSON 数组文件，列出要一起带走的历史文件或运行目录。选择组报告或组成员时，导出器会逐一复核并收齐原组。用 `unpack` 或 `project_import` 导入，查看 `indexedRuns` 中可按编号回查的记录。仅冻结文件随包保存时，可用原规格重新实测。外部世界底本需要单独保留。

`ProjectArchive.export(project, output, blueprint, spec, extras)` 把指定候选与冻结验收一起写入 `.rsproj`。参数按顺序为工程、输出路径、蓝图路径、测试规格 JSON 路径和额外运行资料的路径列表。包内保存源码、依赖、版本档案、锁文件以及选定的运行资料。默认仅携带工程所需内容。额外资料可勾选 JSON 报告、事件和快照，导出摘要列出实际包含与排除的文件。

运行号列表 `runs` 选择原始运行。未改输入的恢复记录会连同父运行一起导出，保留恢复方式和对照结果。恢复记录不会增加原验收的独立样本数。改过输入的探索分支须按自己的诊断规格留存。

### 为接收方选择观测格式

默认的兼容导出可供旧版工具使用。对于[已封存的新运行](history.md#保留哪些文件)，导出器在包中写出旧版所需的 `observations.json` 和历史记录，源目录保持原样。旧版缺失的观测不会因此补齐。

接收方支持 `observations.embedded/1` 时，可以紧凑导出。每次运行的完整观测只存一份，随 `history.rsev` 一起保留。导入后可直接读取，不必保留一份解压后的明文。两种格式选取的范围相同，均不转移本机授权或可用预算。

以下命令沿用[工具教程](tools.md)里的输出目录 `$dir`、工程 `$project`、编译结果 `$c` 和对应的原版运行 `$run`。用 `--extras` 指定报告，`--compact` 选择紧凑格式。省略 `--compact` 则按兼容格式导出。

```powershell
$files = Join-Path $dir 'runs.json'
ConvertTo-Json -InputObject @($run.report) | Set-Content $files -Encoding utf8NoBOM
.\rsl.bat pack "$dir/twin-compact.rsproj" --project $project --blueprint $c.blueprint `
    --spec $c.spec --extras "@$files" --compact
.\rsl.bat unpack "$dir/twin-compact.rsproj" --out "$dir/twin-compact"
```

通过 MCP 或 Java 调用 `project_export` 时传 `compact=true`。Python SDK 可用 `client.project_export(blueprint, out, project=project, spec=spec, extras=[report], compact=True)`。这里的 `report` 是原版报告路径。电路预检没有原版报告。

紧凑导出需要所选运行和关联成员都具备完整、可复判的内嵌观测。只带旧明文或只能回看的记录会令导出停止。根据提示的运行号改选记录，或使用兼容格式导出。

### 快照和导入检查

要让另一台电脑从相同边界续跑，先检查 `history_show` 的 `snapshots`，把实际需要的 `history/0/pre-8.rssp` 等文件的完整路径逐个填入 `extras`。单选运行目录会携带报告和事件，快照需要单选。导出器核对快照对应的运行、候选、规格、试验、时刻和脚本游标。`snapshots` 清单记录随包携带的文件。导入后，`saved` 表示采集时曾写入文件，`available` 表示当前位置仍能读取。查看 `missingAttachments` 可知清单里哪些运行附件缺失。

`ProjectArchive.extract(archive, destination)` 解到新目录。导入摘要中的 `missingDependencies` 列出缺失或不完整的锁项，`missingDependencySources` 列出找不到的依赖源码，`missingFiles` 列出缺失的蓝图、规格或档案。新锁保存依赖源码路径清单，旧锁只能检查整个包是否缺少源码。

检查 `missingRevisions`、`revisionConflict` 和 `lockConflict`，可分别看到语义修订缺项、修订冲突和产物内嵌锁冲突。`currentSemantics` 为真表示所需修订齐全且一致，当前工具支持该修订，且没有内嵌锁冲突。重判仍需原始观测、计量和执行回执。用摘要中的 `blueprint` 和 `spec` 查阅原候选和规格。依赖齐备后可用 `Project.open(destination)` 离线重编，另行比较源码、实物和规格。

结构交换由 `dev.rsl.exchange.StructureExchange` 处理。`write(path, bp)` 根据后缀选择原版结构 NBT 或 Litematica，输出文件旁的 `.exchange.json` 记录偏移与格式损失。原版 NBT 把最小角归零。可用 `read(path, profileId, dimension, min)` 恢复局部格位。Litematica 的区域保留原偏移，读取时附加偏移通常为 `Pos.ZERO`。跨维度时按分区输出文件，按转换清单核对维度和各自锚点。

命令行导出修复副本时，用修订后的源码和冻结规格打包。导出前会核对修订与档案。源工程保持原样。包中的 `examples/twin-pass.rsproj` 可用[上手指南](guide.md)中的复测脚本验证。
