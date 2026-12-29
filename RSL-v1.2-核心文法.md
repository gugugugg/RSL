# RSL v1.2 核心文法

[返回总体方案](./RSL-总体设计方案-v1.2.md#language) · [词法](#lex) · [表达式](#expr) · [定义](#decl) · [构建与装配](#build) · [试验](#test)

本文件与总体方案共同规定语言。正文给出阶段、类型、权限、效果和诊断。这里用扩展巴科斯范式列出核心句法。引号内为代码原文，方括号表示可选，花括号表示重复，圆括号用于分组，竖线表示择一。产生式末端换行结束。`Name` 是一个标识符，`Path` 是以点连接的名称。`NL` 是按第 1 节保留的语句边界。`End` 表示一个或多个 `NL`，在右花括号或文件尾前也可省略。示例中的库名、属性名与命名空间按已锁定依赖解析。示例中的英文是源码，语法记号不会写入源文件。

<a id="lex"></a>
## 1　字符、记号与换行

- UTF-8。换行统一按一个换行处理。字符串和字符之外，空格与水平制表符分隔词。标识符只用 `[A-Za-z_][A-Za-z0-9_]*`，区分大小写。类型和体名用首字母大写的驼峰写法，其余名称遵循总体方案约定。命名风格只影响格式提示。
- `//` 到行末，`/*` 到第一个 `*/`，块注释不嵌套。注释相当于空白，保留其中的换行。字符串、字符中的注释标记是内容。双引号字符串和单引号字符不跨行，支持 `\n`、`\r`、`\t`、`\\`、`\"`、`\'` 及 `\u{...}`，花括号内为一至六位十六进制 Unicode 标量值。字符解码后恰为一个标量。无效转义、未闭合字面量或注释在原处报错。
- 十进制整数至少一位，前导零不改变进制。小数点后必须接数字。指数用 `e` 或 `E`、可选正负号和数字。符号单独成词。数字后紧跟已知单位时构成量值，如 `2rt`、`0.5s`，带后缀的量值允许 `gt rt s min h`，均为游戏时间。实耗秒、格数、角度、游戏时间频率和物品数使用具名单位 `wall.s`、`unit.block`、`unit.deg`、`unit.hz`、`unit.item` 与乘法组合，例如 `2 * wall.s`。`unit.hz` 表示每游戏秒一次。未识别的数字后缀报错。`0..=15` 和 `0..<16` 的第一个点不属于数字。
- `true false let var const if else for return match fn type record enum module import pub` 为保留字。其余词在对应产生式中按上下文识别，包括 `input`、`output`、`from`、`on`、`as`、`div`、`in` 和 `step`。成员和具名参数位置接受上下文词。语句头与声明关键字重名时，后接赋值、成员访问或下标的左值优先识别为赋值，故 `setup = 2gt` 与 `setup { ... }` 可区分。
- 多字符记号最长匹配。解析已进入类型实参或形参表时，在要求闭合处优先剥离一个 `>`，再继续扫描，故 `Bits<4>=0` 依次关闭类型并赋值。连续右尖括号逐个关闭相应嵌套，`Signal<Bits<N>>` 有两层，普通表达式 `x >> 1` 是右移。普通表达式中显式泛型调用只在前一记号为被调名称时以紧接名称的 `<` 开始，完整参数表后必须紧接 `(`，例如 `tryAs<Int>(v)`。其余按关系运算符解析。泛型中的复合常量表达式写在圆括号内，其内部按普通表达式处理。
- `+X -X +Y -Y +Z -Z` 在期望操作数位置、两字符紧邻且字母是完整标识符时是方向。`-Xoff` 表示对 `Xoff` 取负。`a+X` 是加法，变量 X 取负可写 `-(X)`。括号、下标、数组字面量、已识别的泛型表未闭合时可续行。上一行末尾还缺右操作数、成员、参数、类型、必需的块或必需的后续短语时续行，例如 `expect eventually p` 尚缺 `within d`。其他完整语句的换行生效，下一行行首运算符不会回接前一行。`else` 紧跟相应的 `if` 块，可另起一行。只在产生式要求 `End` 的地方保留结束行的 `NL`。文件首尾空行和已自成边界的定义块、阶段块或语句块后的空白忽略。`let x = match v { A => 1, B => 0 }` 末尾是表达式的右花括号，外面的简单语句仍需 `End`。

<a id="expr"></a>
## 2　表达式

下列产生式从低优先级到高优先级。重复的二元运算从左向右结合。条件选择与幂向右结合，幂高于前缀。比较、相等共用一个不可连写的层级。`=` 不能作为表达式。`as` 的数值转换限定在圆括号内，防止与实例命名、导入别名和事件绑定冲突。

```ebnf
Path        = Name { "." Name }
Expr        = Choice
Choice      = Or [ "?" Expr ":" Choice ]
Or          = And { "||" And }
And         = Compare { "&&" Compare }
Compare     = Range [ ("==" | "!=" | "<" | "<=" | ">" | ">=") Range ]
Range       = BitOr [ ("..=" | "..<") BitOr [ "step" BitOr ] ]
BitOr       = BitXor { "|" BitXor }
BitXor      = BitAnd { "^" BitAnd }
BitAnd      = Shift { "&" Shift }
Shift       = Sum { ("<<" | ">>") Sum }
Sum         = Product { ("+" | "-") Product }
Product     = Prefix { ("*" | "/" | "div" | "%") Prefix }
Prefix      = ("!" | "~" | "+" | "-") Prefix | Power
Power       = Postfix [ "**" Prefix ]
Postfix     = Atom { "." Name | "[" Exprs "]" | [ TypeArgs ] Args }
Atom        = Name | Literal | Direction | "(" Expr [ "as" Type | "," Exprs ] ")"
            | "[" [ Exprs ] "]" | Match
Literal     = Integer | Decimal | Quantity | Character | String | "true" | "false"
Exprs       = Expr { "," Expr }
Args        = "(" [ Arg { "," Arg } ] ")"
Arg         = [ Name "=" ] ( Expr | Lambda )
Lambda      = (Name | "(" Names ")") "=>" Expr
Names       = Name { "," Name }
Match       = "match" Expr "{" Arm { "," Arm } "}"
Arm         = Path [ "(" Names ")" ] "=>" Expr
```

`Literal` 的各词类按第 1 节识别。实参位置先识别 `Name =` 的具名绑定和 `=>` 的参数表。位置参数在具名参数前，重复与未知参数均报错。内联表达式 `i => expr` 的参数由接收它的已知操作给出，只用于逐项构造与集合变换，遵循所在阶段，不能将世界操作装进值。`match` 必须穷尽 `enum`、`Optional` 或 `Result` 的分支，每种标签一次，分支参数只在本臂可见。没有默认补值。例如 `match x { Some(v) => v, None => 0 }` 明确选择了 0。

| 写法 | 绑定或类型规则 |
|---|---|
| `-2 ** 2`、`2 ** 3 ** 2` | 分别为 −4、512。整数幂指数须为非负整数，普通定型结果检查溢出 |
| `a ^ b & b`、`a < b < c` | 第一式先算与，第二式拒绝。应写成两个比较再用逻辑与连接 |
| `a << 1 + 1` | 先加后移。移位数须为非负整数，定宽移位数小于位宽。右移有符号数补符号位，无符号与位组补零。普通整数左移检查溢出，位组移出位丢弃 |
| `p[0..<4]`、`p[3..=0 step -1]` | 顺序分别为 0 到 3 和 3 到 0。开区间上界不可省略，类型的无上界范围单独处理 |
| `!a`、`~b` | 布尔非与逐位取反分开。`&`、`^`、`\|` 对布尔值是非短路逻辑，对同宽位组为逐位操作 |
| `false && bad()`、`flag ? x : y` | 普通值按需求值，表达式两臂类型须可统一。物理线路选择须具有两个合法输入 |
| `(x as Int)`、`tryAs<Int>(x)` | 前者执行已要求的精确转换，后者把可预期的不匹配表示为结果值 |

<a id="decl"></a>
## 3　文件、类型和局部语句

```ebnf
File        = "module" Path End { Import } { [ "pub" ] Definition }
Import      = "import" Path [ "as" Name ] End
Definition  = Alias | Record | Enum | Function | Body | Test | Implementation
Alias       = "type" Name [ Generics ] "=" Type End
Record      = "record" Name [ Generics ] "{" { Field End } "}"
Enum        = "enum" Name "{" Names "}"
Function    = "fn" Name [ Generics ] Params "->" Type Block
Generics    = "<" Generic { "," Generic } ">"
Generic     = Name [ ":" Type ]
Params      = "(" [ Param { "," Param } ] ")"
Param       = Field [ "=" Expr ]
Field       = Name ":" Type
Type        = [ "readonly" ] ( Path [ TypeArgs ] | "(" Type "," Type { "," Type } ")" )
              [ "[" Bound ( ".." | ("..=" | "..<") Bound ) "]" ]
Bound       = [ "-" ] ( Integer | Decimal | Quantity | Path ) | "(" Expr ")"
TypeArgs    = "<" TypeArg { "," TypeArg } ">"
TypeArg     = Type | Integer | Quantity | "(" Expr ")"
Body        = Kind Name [ Generics ] [ Params ] Block
Kind        = "structure" | "redstone" | "component" | "machine" | "environment"
Implementation = "impl" Path "for" Path End
Block       = "{" { Stmt } "}"
Stmt        = Binding End | Write End | "return" Expr End | Postfix End
            | "if" Expr Block [ "else" Block ] | "for" Name "in" Expr Block
            | "generate" Block | Build | Logic | Environment | Trial
Binding     = ("let" | "var" | "const") Name [ ":" Type ] "=" Expr
Write       = Target "=" Expr
Target      = Name { "." Name | "[" Exprs "]" | "." "at" "(" Expr ")" }
```

- 文件必须声明模块，章节中的单条定义或片段放在相应模块或体内。定义块和独立块的右花括号自身形成边界。普通表达式中 `Postfix` 的 `TypeArgs` 仍须满足第 1 节的紧邻名称规则，仅用 `rows[i]<T>(x)` 不能形成泛型调用。`Postfix End` 必须以调用结束，且用于有声明效果的调用，如 `uncovered(...)`。依次识别专用语句、赋值、一般调用，不能用任意表达式充当语句。`Target` 中 `.at(p)` 与 `[p]` 等价。
- 无别名的导入以末段名绑定该模块。有 `pub` 的定义可按模块名访问。`TypeArgs` 的名称按对应形参的种类解析，`T` 是类型形参，`N: PositiveInt` 是常量形参。常量名在实参表中可以直接写成 `Bits<width>`，复杂式写成 `Bits<(width + 1)>`。`Type` 内的 `Int[1..]` 允许无上界。函数要在所有可达路径返回声明类型的值。块中出现的局部变量按总体方案第 3 章处理。
- `Stmt` 是句法并集。`return` 用于函数，构建语句用于建造体，`logic` 用于行为元件，世界操作只在试验或环境指定的行为脚本中有效。与阶段冲突时在原语句处报错。配置块中 `size`、`origin`、`setup`、`mount` 等字段赋值由相应对象的字段表检查。未定义的名字不会因出现在赋值左侧而自动声明。
- 实例句柄写成 `Instance<BodyName>`。公开面依赖值参数时，在体名后列影响公开类型的常量实参，如 `Instance<Counter<4>>`，此处 `Counter<4>` 表示句柄所指的已具体化类型，创建实例仍写 `Counter(4)`。`Structure`、`Redstone`、`Component<P>` 表示体定义，调用时才产生句柄。`P` 是带已声明公开面的元件规格。`impl Compact for AdderPort` 将已定义的 `Compact` 登记到此规格的备选实现，不能替代契约核对。


<a id="build"></a>
## 4　构建、端口和装配

```ebnf
Build       = [ "default" ] "anchor" Name "=" Expr End
            | ("set" | "override") Target "=" Expr [ Policy ] End
            | Target "=" Expr Policy End
            | "patch" Target Block | "fill" Expr "with" Expr [ Policy ] End
            | "replace" Expr "with" Expr "in" Expr [ Policy ] End
            | ("clear" | "reserve") Expr [ Policy ] End
            | "inventory" Target Block | "entity" Name "=" Expr End
            | "wire" Name "on" Target "via" Expr [ "fixed" ] End
            | "bind" "signal" Field "to" Target End
            | Port End | "expose" Target "as" Name End
            | "connect" Target "->" Target ("auto" | Using [ Args ]) End
            | "place" Postfix [ "as" Name ] [ Using ] Position
            | "part" Name "in" Expr Block
            | "require" Expr End | "prefer" Goal End
            | "requires" "environment" "{" { Expr End } "}"
Policy      = "policy" ("strict" | "sameOnly" | "replace")
Port        = [ "readonly" ] ("input" | "output" | "inout") Field
              [ "at" Expr [ "face" Expr ] ]
Using       = "using" Path
Position    = [ "anchor" Name ] Located End | "parts" "{" Mapping { Mapping } "}"
Located     = ("at" Expr | "relative" "to" Target "at" Expr) [ Pose ] [ Mobility ]
            | ("dock" Name "to" Target | "in" Expr | "auto") [ Pose ]
Pose        = "up" Direction [ "forward" Direction ] [ Mirror ]
            | "forward" Direction [ Mirror ] | Mirror
Mirror      = "mirror" ("X" | "Y" | "Z")
Mobility    = "fixed" | "flexible" "within" Expr [ "allow" "rotations" Expr ]
Mapping     = Name ("as" Name | "into" Name [ "anchor" Name ] "at" Expr [ Pose ]) End
Goal        = Objective | "pareto" "{" Objective End { Objective End } "}"
            | "weighted" "{" Term End { Term End } "}"
Objective   = ("minimize" | "maximize") Expr
Term        = Objective "weight" Expr "scale" Expr
Logic       = "logic" Block | "state" Field "=" Expr End
            | [ "timing" ] "on" "rising" "(" Target ")" Block
```

不带操作词和策略的 `Target = Expr` 统一按 `Write` 解析，目标为构建体中的格位时采用构建赋值规则。带 `set`、`override` 或 `policy` 时按专用写法解析。`policy` 指定本次写入，体内字段 `writePolicy` 指定当前体的默认值，工程清单的同名字段给缺省值。`patch` 中的属性与 `inventory` 中的 `slot[i]` 按宿主对象公开字段解释。

`place` 的被放置项可以是新构造式或未放置的句柄，后接 `as` 的是实例名。以 `parts` 结尾的放置不再接受整体定位短语。普通定位的 `fixed` 与 `flexible` 只跟确定了参考姿态的 `at` 或 `relative to` 一起使用。自动对接或区域内的固定姿态要求用方向、镜像或独立硬约束表达。`expose` 只转出调用方已能访问的成员。具名公开分区与可访问的内部成员分开解析。

在 `connect` 里，`using` 指定的连接器可以接收实参。比如已登记的阈值连接器可写作 `connect emitter.send -> recorder.read using Threshold(1)`。实参按连接器对应的元件形参绑定。连接器是否支持这些参数、两端的接口和分区条件，在展开时核对。`place` 的 `using` 仍然只选择实现名称。

在 `logic` 内可以声明状态、时序和上升沿块。`timing on rising` 含时间字段，`on rising` 写下一状态，普通逻辑赋值驱动输出。生成期的条件和循环可展开多份这些声明，不能让运行信号增删实例。每个 `require`、`prefer` 只作用于其所属定义和展开后的对应实例。


<a id="test"></a>
## 5　环境与试验

```ebnf
Environment = "use" Postfix End | "player" Name PlayerFields End
PlayerFields = "at" Expr [ "mode" Name ] [ Block ]
             | "mode" Name [ Block ] | Block
Test        = "testbench" Name [ Params ] "for" Postfix [ "in" Postfix ] TestBlock
TestBlock   = "{" ( Phases | "cases" "(" Names ")" "in" Expr "{" Phases "}" ) "}"
Phases      = [ "setup" Block ] "timeline" Block [ "teardown" Block ]
Trial       = "drive" Target "=" Expr End | "wait" Expr End
            | "inject" Expr "into" Target "as" Name End
            | "observe" Expr "as" Name End | "report" Expr End
            | "expect" Check End
            | "expect" "all" "{" Check End { Check End } "}"
Check       = "eventually" Expr "within" Expr
            | "always" Expr "for" Expr | Expr
```

同名 `player` 按环境展开顺序合并。每次至少写一个字段或动作块，未指定的字段保留原值。动作块整体替换，空块 `{}` 清空动作。展开结束时必须同时具备位置和模式，缺少任意一项都会报 `PLAYER_BINDING`。启动顺序按首次声明排列。

单测环境时 `for` 后只写环境构造，其他独立测试在 `in` 后提供环境。`cases` 的每一行与绑定名称一一对应，重新建立一次独立试验。`inject` 与 `observe` 的名字只在本次运行、相应声明之后可用。前者产生实体或批次引用，后者订阅记录。区域注入的取点、订阅起点和速率窗口见[总体方案第 5.5 节](./RSL-总体设计方案-v1.2.md#scenes)。普通调用及 `if`、`let`、`match` 等可出现在符合阶段的脚本中。

`expect all` 内各项共享起点、分别推进自己的观察，组内不能执行世界动作。各项无须重复 `expect`。若要两路都从 0 起在 5gt 内响应，写成下例。连续两条普通 `expect eventually` 的第二条从上一条恢复的位置开始。

```rsl
expect all {
    eventually dut.a.value within 5gt
    eventually dut.b.value within 5gt
}
```

`require latency(source, destination, from = rising, to = rising) <= 7gt` 中的两个边沿均为必填项，各取 `rising` 或 `falling`。可选具名参数 `pairing` 在该位置取 `fifo`、`merge`、`broadcast` 或 `keyed`，默认 `fifo`。仅 `keyed` 还要求具名参数 `requestKey` 和 `responseKey`，两者引用同类型强度口或等宽的多位数字口。布尔口不能充当配对标识。详见[实测配对及端点规则](./docs/timing.md)。

`requires environment` 中的 `during(span, condition)` 为区间前提。`firstRise` 与时长直接比较是断言中的查询简写，比较完整返回值时遵循[总体方案第 7.6 节](./RSL-总体设计方案-v1.2.md#judgement)。其余信号、事件、几何、物品及统计函数按所选版本的库签名绑定。游戏内容、库和连接器的名称不进入文法关键字表。
