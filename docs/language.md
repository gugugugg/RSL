# 用 RSL 0.1.0 搭建和测试红石机器

机器、结构、逻辑、环境与测试都写在 `.rsl` 文件里。先从发行包根目录打开 PowerShell 7，运行 `.\rsl.bat check --project examples/twin`。看到 `STATIC_OK` 后即可做下面的练习。静态编译需要 Java 25，真正测延时还要准备本地游戏服务端，见[工具参考](tools.md)。

## 从四路延时线开始

目标是每隔两格放一条延时线，对外接出第一路的输入和输出，检查上升沿是否在第 8 游戏刻到达。练习使用发行包自带的[标准库延时线](../library/official/rsl/std/0.1.0/src/timing.rsl)。每路有四块石头、两段红石粉和两个中继器。

在发行包内创建新目录，沿用示例工程的目标配置和同版本依赖锁。以下各节共用 `$project`。

```powershell
$project = 'work/bank'
New-Item -ItemType Directory -Path "$project/src" | Out-Null
Copy-Item -LiteralPath '.\examples\twin\profiles' -Destination $project -Recurse
Copy-Item -LiteralPath '.\examples\twin\rsl.lock' -Destination $project
```

保存以下内容为 `work/bank/rsl.toml`。`version` 是你的工程版本，`language` 是语言版本。以后增减依赖时请按[包管理说明](packages.md)更新锁文件。

```toml
[project]
name = "lesson.bank"
version = "0.1.0"
language = "1.0"
entry = "lesson.bank.Bank"

[target]
minecraft = "26.4.1"
loader = "fabric"
profile = "profiles/lab-fabric.json"

[dependencies]
"rsl/std" = "0.1.0"
```

保存以下内容为 `work/bank/src/bank.rsl`，编码使用 UTF-8。

```rsl
module lesson.bank
import std.timing as timing

type LaneCount = Int[1..=16]

fn spacing(index: Int) -> Int {
    return index * 2
}

machine Bank(lanes: LaneCount = 4, tail: Duration = 2rt) {
    let row = array(lanes, timing.Lane(tail = tail))
    generate {
        for i in 0..<lanes {
            place row[i] at (0, 0, spacing(i))
        }
    }
    expose row[0].src as start
    expose row[0].dst as finish
}

environment Lab {
    world = empty(mc.overworld)
    chunks = loaded
    mount = Pos(0, 80, 0)
}

testbench FirstLane for Bank() in Lab() {
    setup {
        drive dut.start = false
        wait 12gt
    }
    timeline {
        drive dut.start = true
        expect dut.start.value
        wait 12gt
        expect firstRise(dut.finish, phase = pre) == 8gt
    }
}
```

先看结构和端口，再读测试。这里手写的 `work/bank` 直接调用默认四路机器。工具包的 `examples/bank` 另给测试增加了 `sizeLimit` 形参，默认测试改用三路。想比较两种绑定过程，可以继续读[参数化阵列](stage1.md)。

```powershell
.\rsl.bat check --project $project
$bank = .\rsl.bat compile --project $project --test FirstLane --json | ConvertFrom-Json
$bank | Select-Object status, cells, counts, blueprint, spec
$bank.ports | Format-Table name, direction, type, pos
```

应得到 32 格，其中石头 16 块、中继器 8 个、红石粉 8 格。`start` 和 `finish` 都属于 `row[0]` 这一路。`blueprint` 指向机器蓝图，`spec` 指向冻结的测试场景。准备好本地服务端后，可运行以下命令。

```powershell
.\rsl.bat test --project $project --blueprint $bank.blueprint --spec $bank.spec --offline
```

两个中继器各设为 `2rt`，所以预期延时为 `(2 + 2) × 2 = 8gt`。把 `tail` 的默认值改为 `3rt` 并重新编译，格数不变，预期第一路变成 `10gt`。保持断言为 `8gt` 就能观察时序失败。这个测试只覆盖第一路。要逐路验证，还需要把其他三路接出并在测试里驱动、采样。

## 读懂程序的展开过程

- `module` 给文件指定模块。一个模块可拆成多个文件。同模块声明可直接使用，跨模块用 `pub` 导出，再用 `import std.timing as timing` 这类语句引入。标识符区分大小写，用英文字母、数字和下划线，首位不能是数字。字符串用双引号，注释用 `//` 或 `/* … */`。
- `type LaneCount` 把路数约束在 1 至 16。调用时可省去有默认值的参数，位置参数写在命名参数之前。显式实参在调用处求值，默认值可以引用前面的形参。
- `let` 绑定的名字不能重新赋值，`var` 可更新。`fn` 在编译时计算值。`generate` 里的循环也在编译时完成，`0..<lanes` 包含 0，排除 `lanes`，`0..=3` 则包含 3。这里依次生成四个位置，Z 分别为 0、2、4、6。游戏中经过多少刻要用测试时间线或实际电路表示。
- `array(lanes, timing.Lane(...))` 生成独立的待放置实例。同一个待放置实例即使另起别名，也只能放置一次。`place` 完成放置，`expose` 把内部端口交给上层。`readonly` 限制通过相应引用修改实例。
- `structure` 常用于几何与方块，`redstone` 组织线路，`component` 封装可复用的端口，`machine` 汇总装配与约束。它们都可以作为入口单独编译。`environment` 指定世界、加载条件和挂载位置，`testbench` 选择被测对象 `dut` 和环境。

## 值、量纲与泛型

| 要表达的值 | 适合的写法 | 使用时注意 |
|---|---|---|
| 整数与范围 | `Int`、`Int[1..=16]`、`PositiveInt`、`Power` | `Int` 是有符号 64 位整数。`Power` 限定在 0 至 15。大整数先转换再计算，例如 `(2 as BigInt) ** 128` |
| 除法与取整 | `div`、`%`、`floorDiv`、`floorMod`、`round` | 整除向零截断，向下取整用 `floorDiv`。`round` 恰好居中时取偶数 |
| 位与布尔 | `Bits<4>`、`Bool`、`addWrap(q, 1)` | 位 0 是最低位。固定宽度回绕用 `addWrap` 明示。逻辑与或用 `&&` 和 `\|\|` |
| 游戏时间 | `Duration`、`2rt`、`8gt`、`1s` | `1rt = 2gt`，`1s = 20gt`。时间线动作需要整游戏刻。单个中继器只接受 1 至 4 个整红石刻 |
| 坐标和集合 | `Pos(0, 80, 0)`、`Size(5, 2, 1)`、`Array<T,N>` | 坐标依次为 X、Y、Z，数组从 0 开始编号 |

用 `as` 做有检查的转换，超出目标范围会报错。允许失败时用 `tryAs` 配合 `match`，明确决定失败分支如何处理。把下面的文件保存为 `work/bank/src/values.rsl`。

```rsl
module lesson.bank

record Pair<T> {
    first: T
    last: T
}

fn count<T, N: PositiveInt>(xs: Array<T,N>) -> Int {
    return N
}

fn toLevel(n: Int) -> Int {
    return match tryAs<Power>(n) {
        Ok(level) => level,
        Err(reason) => 0
    }
}

structure Row {
    let bounds = Pair<Int>(2, 5)
    let width = count([1, 2, 3]) + toLevel(bounds.last)
    self[0..<width, 0, 0] = mc.stone
}
```

运行 `.\rsl.bat compile Row --project $project`。`T` 是元素类型，`N` 是从实参推导出的数组长度。这里 `N = 3`，`bounds.last = 5`，结果是 8 格石头。把 5 改为 16，转换会走 `Err` 分支，宽度退回 3。回退为 0 是 `toLevel` 的选择。

## 局部坐标、锚点与线路

把下面的代码保存为 `work/bank/src/spaces.rsl`。

```rsl
module lesson.bank

structure Plinth {
    size = Size(5, 2, 1)
    origin = Pos(2, 0, 0)
    default anchor center = Pos(0, 0, 0)
    anchor end = Pos(2, 0, 0)
    fill self[-2..=2, 0, 0] with mc.stone
    replace mc.stone with mc.glass in self[0, 0, 0]
    clear self[-2, 1, 0]
    reserve self[2, 1, 0]
}

machine Oriented {
    place Plinth() as base anchor end at (10, 0, 20) forward -X mirror X
}

redstone Line {
    self[0..<4, 0, 0] = mc.stone
    wire dust on self via [(0, 1, 0), (3, 1, 0)]
    bind signal tap: Signal<Bool> to dust[2]
    input src: Signal<Bool> at self[0, 1, 0] face -X
    output dst: Signal<Bool> at self[3, 1, 0] face +X
}
```

```powershell
.\rsl.bat compile Oriented --project $project
.\rsl.bat compile Line --project $project
```

`Plinth` 给出了尺寸和原点。每个轴的合法索引从 `-origin` 开始，排除 `size - origin`，所以这里 X 可以写成 `-2..=2`。`self` 指向当前对象。`fill` 批量写入，`replace` 只替换匹配的方块。`clear` 要求该格为空气，`reserve` 保留空间，未提到的格子没有这两种要求。因而 `Oriented` 有 7 个有要求的格子，材料只有四块石头和一块玻璃。

`at` 给出所选锚点在父坐标系中的位置。这里用 `end` 替换默认的 `center`。经过 `forward -X mirror X`，局部 `(2,0,0)` 落在 `(10,0,20)`，局部原点落在 `(10,0,22)`。查错时先明确在说哪个实例的局部格，再用工具的 `locate` 查询机器格。挂载到世界还要考虑分区和挂载点。

`Line` 在石头上铺出四格红石粉。`via` 的两个端点都计入路径，折线使用同一高度的轴向线段。`dust[2]` 指第三格，`bind signal` 给它起内部信号名。对外端口还要写方向、类型、格子和接入面。`Signal<Bool>` 表示有电或无电，`face -X` 指这一端从负 X 面接入。

## 组合逻辑和时序逻辑

[logic 示例](../examples/logic/src/logic.rsl)包括两个可独立编译的元件。这里摘出设计部分，配套的真值表和复位序列都在同一文件。

```rsl
module demo.logic

component HalfAdder {
    input a: Signal<Bool>
    input b: Signal<Bool>
    output sum: Signal<Bool>
    output carry: Signal<Bool>
    logic {
        sum = a ^ b
        carry = a & b
    }
}

component Counter(width: PositiveInt = 4) {
    input clk: Clock
    input reset: Signal<Bool>
    output count: Signal<Bits<width>>
    logic {
        state q: Bits<width> = 0
        timing on rising(clk) {
            setup = 2gt
            hold = 2gt
            validAfter = 8gt
            minPeriod = 12gt
        }
        on rising(clk) {
            q = reset ? 0 : addWrap(q, 1)
        }
        count = q
    }
}
```

```powershell
.\rsl.bat compile HalfAdder --project examples/logic --test Truth
.\rsl.bat compile Counter --project examples/logic --test CounterTiming
```

`HalfAdder` 的两个输出是异或与按位与。`Counter` 用 `state` 保存四位计数，在时钟上升沿采样 `reset`。复位为真时写入 0，否则加一并在 15 后回到 0。`count[0]` 是最低位。

`timing` 约定输入在采样沿前后各稳定 2gt，输出从沿后第 8gt 起有效，相邻上升沿至少间隔 12gt。`on` 描述在该沿计算什么。测试要按此约定驱动和读取。改了位宽还要同步修改逐位断言。0.1.0 的物理综合只覆盖已实现的逻辑和时钟模式，先用 `compile` 检查能否落成电路，再用 `test` 检查真实时序。

## 写能区分对错的测试

写时间线时要区分动作前后。开头写 `wait 4gt`，接着执行 `expect`，就会读到 `post(4)`。这时再写 `drive`，它最早在第 5 刻生效。若要在第 4 刻施加驱动，先写这次 `drive`，再用期望表达式回看之前的窗口。

`setup` 在时间零点前准备输入。`timeline` 从 0gt 开始，`drive` 写输入，`wait` 推进时间，`expect` 提交断言。`pre` 是本刻动作前的样本，`post` 是动作后的样本。同一刻的多个动作仍有先后顺序。`teardown` 单独执行清理，清理结果不用于满足正文断言。`cases` 的每一组实参从基线重新开始。

| 想确认什么 | 已有写法及示例 |
|---|---|
| 起始状态和延时 | [twin](../examples/twin/src/twin.rsl) 先查两路输入输出都低，再检查 `heldHigh(dut.inA, 0gt..=12gt)` 和 `firstRise(dut.outB, phase = pre)`。先等待到窗口结束，再查过去的样本 |
| 稳态与输入保持 | [logic](../examples/logic/src/logic.rsl) 用 `expect always … for 4gt` 检查后续窗口，用 `heldAt(dut.a, a, 0gt..=44gt)` 回查整个区间 |
| 事件先后 | [validation](../examples/validation/src/validation.rsl) 的 `Ordered` 和 `ReverseOrder` 交换同刻两次驱动的顺序，用 `ordered(rise(dut.inA), rise(dut.inB))` 区分 |
| 容器内容和朝向 | 同一文件的 `Inventory` 在 `dut.rack.shelf[1, 1, 0]` 注入物品，检查 `blockAt`、`stateAt` 和 `quantity`。`WrongQuantity` 故意把 4 写成 5，可用于确认断言会失败 |
| 实体或环境 | `Entity` 用 `entityCount` 统计指定格内相应种类的实体。`EnvironmentOnly` 单测 `Lab()`，其空夹具只用于测试 |
| 只收集数据 | `Measurement` 用 `observe` 绑定观测表达式，`report` 记录结果。没有判定断言时只能得到测量结果 |

`expect eventually … within 2gt` 要求在窗口内至少一次为真，`always` 要求窗口内持续为真。上表的省略号代表需要填写的布尔表达式。编译多测试工程时显式选定测试，例如 `.\rsl.bat compile Rig --project examples/validation --test Inventory`。

## 从单个元件扩展到整机

- [cascade](../examples/cascade/src/cascade.rsl) 固定左路，让右路在 `flexible within box((4, 0, 0), (12, 0, 0))` 内选择位置。`box` 包含两个端点。`connect left.dst -> right.src auto` 请求自动布线。`require` 给出硬约束，`prefer minimize volume()` 用于比较可行布局。静态延时约束仍需用 `CascadeTiming` 实测。
- [space](../examples/space/src/space.rsl) 展示方块状态、门的上下半部、`inventory` 槽位、`patch` 修改状态、带速度的矿车和嵌套旋转。设计中的初始库存随蓝图保存，测试中的 `inject` 只影响本轮试验。
- `connect a.tx -> b.rx using Threshold(1)` 把参数交给工程登记的连接器。先在工程中指定连接器实现及其输入和输出端口，再核对位宽、方向和分区。用 `place ... using` 选择整个实现时只写名称。
- [relay](../examples/relay/src/relay.rsl) 用 `part` 分开主世界和下界。每个分区有自己的局部坐标，跨维度的实体端口显式使用 `using PortalLink`。编译成功只说明连接已建立描述，传送结果要在相应世界验证。

环境体里的 `player guide at Point(27.5,95.0,42.5) mode creative` 定义虚拟玩家。继承环境后，可以用 `player guide at Point(26.5,92.0,41.5)` 只改位置。模式与已有的动作保持原值。提供动作块会替换已有动作，空块会清空动作。最终缺少位置或模式时，编译器会报 `PLAYER_BINDING`。

### 固定输入与反馈

[派发工程](../examples/dispatch/src/station.rsl)在同一台机器上演示两种日程。`Fixed` 把下一条命令固定在第 4gt。`Feedback` 使用 `expect eventually armed(dut.ready.value) within 8gt`，由本次实际读取结果决定下一条命令的时刻。复测时保留策略，重新观察本次响应。同一游戏刻里的多条 `drive` 按源码顺序执行。

`require` 会保留登记时的局部值、索引、端口和所属实例。换一种实现时，调用方、公开要求与原验收继续生效，旧实现的私有要求由新实现的要求替代。没有足够依据的限制在 `effectiveObligations` 中标为 `UNKNOWN`。见[验收组与分阶段编译](stage2.md)。

下一步可按[工具参考](tools.md)复现双路延时差异，从观测定位到 `b.tail`，保留原测试再比较修订后的蓝图。
