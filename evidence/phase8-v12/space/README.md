# A01 语言与空间装配

从工程根目录执行，使用 JDK 25、Python 3 和已备好离线引擎的交付包。下方命令以 PowerShell 7 为例。将 `$kit` 指向解压后含 `rsl.bat` 和 `tools/lib` 的目录，并给出新的 `$work` 保留每轮独立记录。

`records/terminal/summary.json` 与 `records/terminal/boundaries.md` 对应 78 个正常入口、97 个拒绝例、96 种姿态和 384 格往返。负例按预期拒绝后计入通过数。原生安装使用独立的 `runId` 和 `site.json` 核对。`records/terminal-freight/summary.json` 记录分开编译和执行后取得的 6 项断言与物资明细。

## 静态编译和坐标反查

```powershell
$kit = (Resolve-Path '.lab/phase8-v12/terminal-kit').Path
$space = 'evidence/phase8-v12/space'
$work = '.lab/phase8-v12/space-replay'
$profile = Join-Path $kit 'examples/twin/profiles/lab-fabric.json'
python -X utf8 -B "$space/verify.py" --kit $kit --profile $profile --results "$work/static"
```

`verify.py` 只用指定包里的工具库编译 `CheckSpace.java`。每个正常入口先一次生成，再将结构、逻辑和布局检查点依次序列化、恢复并物化，比较格、端口、实体、库存、分区及来源等数据，再写出并读回 `.rsbp`。负例核对阶段、诊断编号、位置及指定的关键细节。可加 `--legacy <旧版档案路径>` 复核旧档案原样往返。

同一脚本另起命令行进程，编译 `project/src/rig.rsl` 的六体工程、`link.rsl` 的三区装配和 `bearing.rsl` 的双层非零锚点样件，最后追加整批写入的冲突例。输出目录中 `summary.json` 记录档案与结果，`boundaries.md` 按分区列初始和运行边界，`assembly/results.json` 可按 `cases[].case` 定位断言，`commands.json` 保存本次命令参数。报错例达到指定诊断才算该项检查通过。

`cases` 中的 `private`、`exposed`、`upright`、`face`、`map`、`used`、`policy`、`impl`、`hold`、`holder`、`relocate` 沿用 G14–G18 原工程。`slot-diff.json` 记录 5 块石头由槽 0 移到槽 1，槽位变化通过 `diff` 单独核对。`records/terminal/fixtures.zip` 保留本轮的 82 份蓝图及 8 份试验规格。在解压目录内可用 `& "$kit/rsl.bat" diff assembly/hold.rsbp assembly/relocate.rsbp --json` 重读这项变化，也可用 `bearing/candidate.rsbp` 复查下方坐标。

可复用刚生成的样件查询坐标。以下两条命令分别从局部格出发和从世界格反查。

```powershell
$jdk = (Get-ChildItem "$env:ProgramFiles/Eclipse Adoptium/jdk-25*" -Directory | Select-Object -First 1).FullName
$java = Join-Path $jdk 'bin/java.exe'
$env:RSL_HOME = $kit
$env:RSL_LIBRARY = Join-Path $kit 'library'
$env:RSL_JOBS = (Resolve-Path $work).Path + '/docs-jobs'
$candidate = (Get-Content "$work/static/bearing.json" -Raw | ConvertFrom-Json).blueprint
$mount = '{"at":[-500,70,21],"up":"+Y","forward":"+X","mirror":"Z","anchor":"offset"}'
$location = @('space', $candidate, '--instance', 'arm.leaf', '--part-id', 'main', '--mount', $mount)
& $java -cp "$kit/tools/lib/*" dev.rsl.tools.Main @location --local '[3,0,1]' --json
& $java -cp "$kit/tools/lib/*" dev.rsl.tools.Main @location --world '[-480,68,19]' --json
```

局部格 `(3,0,1)` 先到分区格 `(-1,-1,-18)`，再到世界格 `(-480,68,19)`。反查命中玻璃。带小数的坐标按连续点处理，整数值连续点可显式用 `--point`。速度附加 `--velocity '[1,-2,3]'`，不计平移。多分区可用 `--source-part` 区分同一实例的多个内部端，`--part-id` 指定最终分区。SDK 与 MCP 入口为 `space_resolve`。

## 原生安装与场地

在共享开发机上用 `lane.py` 将原生服务端运行纳入统一队列。独立机器没有该文件时，Python 命令中省略 `.lab/phase8-v12/lane.py` 或 `$lane` 参数。导出档案时可直接运行 `& "$space/Export-Profile.ps1" -Kit $kit -Results "$work/target" -Id actual`。档案应来自本次使用的目标服务端。

```powershell
foreach ($case in @('freight','grid','world','moved','worldops','reject','reopen')) {
    python -B .lab/phase8-v12/lane.py "$space/verify_native.py" --kit $kit --profile $profile --case $case --results "$work/$case"
    if ($LASTEXITCODE) { throw "请检查 $work/$case" }
}
```

如需重新导出档案，可执行下方命令。脚本从实际注册表导出实体初始宽高及可随机刻方块，再检查矿车和掉落物的形状。

```powershell
python -B .lab/phase8-v12/lane.py "$space/Export-Profile.ps1" -Kit $kit -Results "$work/target" -Id actual
$profile = "$work/target/actual/profile.json"
```

| 入口 | 现场核对 |
|---|---|
| `freight` | `native/src/freight.rsl` 重用同一平台，一侧先镜像。读回两个木桶、两辆漏斗矿车及两堆钻石，核对独立 UUID、世界落点、速度、朝向、槽号、堆叠上限和物品总数。 |
| `grid` | `worldmulti.rsl` 主世界和下界各挂两端。核对非零锚点、四个挂载名、六格实际方块和完整实例路径。 |
| `world`、`moved` | `world.rsl` 的同一机器格 `(-1,0,2)` 在两次挂载下分别对应世界格 `(-33,74,19)` 和 `(-12,74,19)`。 |
| `worldops`、`reject` | 前者核对两世界点差及短路条件。后者反转负坐标条件，核对安装前拒绝的 `SITE_FAIL`、环境责任、`runId` 和场地证据。见 `records/terminal-reject/test.json`、`site.json` 及 `summary.json`。 |
| `reopen` | `reopen.rsl` 在下界重复开局。两次木桶槽 7 都只有 8 枚金锭，首轮准备后才出现 6 颗钻石及一辆临时矿车。核对两套中继器的档位、朝向、锁定值，检查初始供电变化在报告中保留原始来源。 |

三项需要与施工比对时，可以改用下方命令代替上面的 `freight`、`grid` 和 `reopen` 循环。先用 `--prepare-only` 各编译一次，输出当前工程的 `candidate.rsbp` 和 `profile.json`。再由 `--resume` 运行这份候选。施工也读取同一份蓝图。

```powershell
$construction = 'evidence/phase8-v12/construction'
$lane = '.lab/phase8-v12/lane.py'
foreach ($case in @('freight','grid','reopen')) {
    python -X utf8 -B "$space/verify_native.py" --kit $kit --profile $profile --case $case --results "$work/$case" --prepare-only
    if ($LASTEXITCODE) { throw "请检查 $work/$case" }
}
foreach ($case in @('freight','grid','reopen')) {
    python -B $lane "$space/verify_native.py" --kit $kit --case $case --results "$work/$case" --resume
    if ($LASTEXITCODE) { throw "请检查 $work/$case" }
}
python -B $lane "$construction/run.py" freight --kit $kit --out "$work/cargo" --blueprint "$work/freight/candidate.rsbp"
python -B $lane "$construction/run.py" yard --kit $kit --out "$work/yard" --blueprint "$work/reopen/candidate.rsbp" --grid "$work/grid/candidate.rsbp"
python -X utf8 -B "$space/verify_worksite.py" --grid "$work/grid" --reopen "$work/reopen" --freight "$work/freight" --yard "$work/yard/result" --worksite "$work/cargo/result/worksite.json" --same-candidate --out "$work/linked.json"
```

`verify_worksite.py` 比对四端挂载、原生读回、再次旋转后的实体速度和朝向、槽位与逐项来源，核对同候选下界施工计划没有临时注入的矿车和钻石。另读取 `site-audit.json` 核对清障审批、预留障碍、未定义格及 64 颗钻石的三种迁移结果。早期的 `records/linked06.json` 已逐项比对独立生成的同设计运货件、四端件和同一候选的下界重开。复查该记录时省略 `--same-candidate`，各组保留实际候选编号。`records/linked07.json` 使用同编号的双车候选，复查参数为 `--same-candidate freight`。`freight.sources` 按实体名保留槽位、速度和朝向的源位置。

终包联测读取施工归档。三个入口都用准备阶段生成的原件，脚本以同组的 `candidateId` 逐一比对。表中给出编号的前八位，完整编号在每个目录的 `prepared.json` 和 `summary.json`。

| 试验 | 候选编号前缀 | 施工核对 |
|---|---|---|
| `terminal-freight` | `fc57af8f` | 两辆车转向后速度分别为 `(-1,0,0)` 和 `(1,0,0)`，朝向分别为 −90° 和 +90°。各车的槽 0 有 6 枚铜锭，槽 3 有 9 块石头。 |
| `terminal-grid` | `944952ea` | 以公开挂载名、维度和实际世界格核对四端，记录包含同维碰撞与跨维同坐标对照。 |
| `terminal-reopen` | `456158f8` | 比对下界施工中的初装槽、清单和实体列表，首轮试验注入不带入施工。 |

```powershell
$records = "$space/records"
$sites = 'evidence/phase8-v12/construction/records/stage8'
python -X utf8 -B "$space/verify_worksite.py" --grid "$records/terminal-grid" --reopen "$records/terminal-reopen" --freight "$records/terminal-freight" --yard "$sites/yard" --worksite "$sites/freight/worksite.json" --same-candidate --out "$work/recheck-linked.json"
```

跨档案核对结果保存在 `records/linked-final.json`。单独读回全套原生记录可执行以下命令。

```powershell
python -X utf8 -B "$space/verify_records.py" --out "$work/recheck-runs.json"
```

`records/terminal-runs.json` 以运行编号列出七项原生记录。六项正常通过。反向条件的 `terminal-reject` 以 `ERROR / SITE_FAIL` 结束，返回的现场记录与该次试验的 `site.json` 一致，归于环境。另对比两份改挂载的蓝图，分别读取去除候选编号的清单并逐文件比对其余内容，确认实际落点改变且构建内容一致。

## 条款定位

| 工作项 | 主要工程和记录 |
|---|---|
| R301 | `region`、`axis`、`turn`、`samecontact`、`selectanchor`。矩阵检查共 24 向乘以无镜像及三种单镜像，两层锚点逐格反查。镜像总线位序另见 `../logic/static.json` 的 `Mirrored`。 |
| R302 | `lateral`、`late`、`recoverpose`、`recoverfixed`、`recoverchoice`、`recoveraxis`、`recoverbase`、`group`、`typed`、`unknown`。未知适配例故意把当前档案副本中的观察者变换标为不支持，检查仍有待验项。 |
| R303 | `patches`、`patchpose`、`patchsolver`、`solverload`、`repeat`、`shared`、`retained`、`bindok`、`boundclear`、`batchturn`、`refill`。原装载或绑定仍在时拒绝整格替换。将装载声明移至新持有者之后可交付。 |
| R304 | `aliascart`、`itercart`、`naked`、`badcount`、`badcapacity`、`badtype`、`duplicate`、`freight`、`reopen`。施工复核见 `../construction` 中的 `freight` 和 `yard`。 |
| R305 | `slatx`、`slatz`、`early`、`negbox`、`halfopen`、`combined`、`rootmotion`、`motorfree`、`motorguard`、`combodust`、`slotcollision`、`cascade`、`cascade16`。Cascade 分别拒绝越过 14 的末格和接受末格 15。父盒绕线参见 `../routing/results/policies.json` 的 `canal`、`narrow`。 |
| R306 | `four`、`bundled`、`mappednet`、`worldmulti`。独立改名保留源实例与源分区，同维并入按目标分区归属。传送门两端实际到达见 `../native/records.zip` 的 `linked02`。 |
| R801 | `six`、`header`、`idpair`、`idpass`、`idforget`、`idrepeat`、`cycle`、`private`。异名六体例从测试头把目标中继器由一档改为三档，参考路保持四档。行为元件独测见 `../logic/records.json` 中的 `TwinSteps`、`Store2` 和 `Store3`，纯环境独测见 `../native/summary.json` 中的 `day01`。 |
| S09、W12 | `world`、`worldops`、`worldmulti`、`worldmat`、`worldbad` 以及 `fixture`。独测可用 `supportFace(self[0,0,0], -Y)` 声明外接面。格外侧须在初装边界之外，装入机器后仍须真实支撑。真实临时石块与既有支撑对照见 `../native/audit.json` 的 `temporarySupport` 和 `../native/records.zip` 中的 `runs/temporary01`、`runs/permanent01`。 |

`coverage.json` 给出 32 条分工范围的状态和入口。`records` 下保留各次集成包的实测记录。原生记录以 `candidateId`、`profileId`、`specId` 及 `runId` 对应蓝图与报告。
