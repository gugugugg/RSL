# RSL 语法与编译期值

`Parser.parse(file, source)` 读取以 `module` 开头的完整源文件，返回 `Ast.Program`。仅解析语句片段或表达式时可用 `parseStatements`、`parseExpression`。三者按[核心文法](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/RSL-v1.2-核心文法.md)解析。`Lexer.lex` 保留注释、空白、换行和文件结束标记。每个词法符号与节点都有 `span()`，`start/end` 是 UTF-16 左闭右开偏移，行列从 1 起。可用 `span.text(source)` 读取原文。`SyntaxError.span()` 指向失败处。

## 解析与调用

```java
var p = Parser.parse(file, source);
var visible = new LinkedHashMap<String, Ast.Decl>();
for (var d : p.declarations()) visible.put(d.name(), d);
var eval = new Eval(visible, file);
var lane = (Ast.Place) visible.get("TwinDelay").body().get(1);
var args = ((Ast.Call) lane.instance()).args();
var values = eval.bind(visible.get("Lane"), args, Map.of());
int delay = Values.ticks(values.get("tail"));
```

在 `examples/twin/src/twin.rsl` 中，第二路的 `delay` 为 6，第一路取默认 4。用 `args.getFirst().value().span()` 可精确选中原文的 `3rt`。跨文件编译时向三参构造器提供按声明查找可见名称的函数。显式实参在调用文件求值，默认值和函数体在定义文件求值。

- `Decl.kind()` 通常与关键字相同。登记 `impl Fast for DelayLine` 时，`kind()` 为 `"implementation"`，`name()` 和 `returnType()` 分别记录已有实现和目标规格的路径。记录字段和枚举项放在 `params()`，可见性由 `exported()` 表示。函数的 `returnType()` 保存返回类型，类型别名的 `returnType()` 保存右侧类型。
- 未提供的名称、表达式与类型使用 Java `null`，集合始终非空引用。RSL 自身的缺失值使用 `None`，不以 Java `null` 代替。
- `a.at(p)` 归为 `Index`。`set a[p] = x`、`a[p] = x` 归为 `Assign`。`a[p] = x policy sameOnly` 产生仅包含该写入的 `Block("policy", …)`，其 `subject()` 保存策略名。
- 放置顺序为 `place DelayLine() as a using Fast anchor start at (0, 0, 0)`，明确位置时默认 `fixed`。使用 `parts` 时，`Place.mode()` 为 `"parts"`，`options().get("parts")` 按顺序保留映射。每项用一个 `Call` 表示，`as` 或 `into` 是操作名，前两个实参是源、目标分区名。并入分区时，锚点、坐标和姿态按具名实参保存。
- `on rising`、`timing on rising` 的块分别用 `"on"` 和 `"timing"` 区分，边沿存入 `subject()`。`expect all` 生成 `Block("expectAll", …)`，每个子句都是独立的 `Expect`，保留本身的模式、时窗与位置。
- `Command.args()` 按书写顺序存放操作数。`fill` 取区域和内容，`replace` 取旧内容、新内容和区域，`override` 取目标和新内容。`Command.name()` 保存线名、注入批次、观测别名或优化方向。
- 权重与参考尺度可写 `prefer weighted { minimize volume() weight 2 scale 128 }`，目标、权重、尺度按顺序存入 `args()`。
- 幂用 `**`，优先级高于一元负号。区间用 `..<` 或 `..=`，省略终点的类型范围写成 `Int[1..]`。泛型调用的类型实参表与被调名称和左圆括号紧邻，如 `capacity<Int,3>(xs)`。复合常量写作 `Bits<(width + 1)>`。
- `match` 用标签穷尽枚举、`Optional` 或 `Result`，用 `Some(x)`、`Ok(x)`、`Err(e)` 提取载荷。内联参数 `i => expr` 和 `(acc, x) => expr` 仅出现在实参位置，`Lambda.names()` 和 `Lambda.body()` 保存绑定名与表达式。
- `-X` 在操作数位置产生方向字面量，`-(X)` 对变量取负，`a+X` 是加法。字符字面量解码后恰为一个 Unicode 标量，例如 `'\u{1F600}'`。注释保留换行，完整的简单语句在换行、右花括号或文件末尾结束。

已有工程仍可使用带块的 `impl Fast for DelayLine { ... }` 定义物理实现，其 `kind()` 为 `"impl"`。抽象接口可以只写 `face -X` 约束朝向。旧调用 `set(a[p], x)` 同样归为 `Assign`。新源码优先使用单独登记、显式端点和直接赋值。

## 值表示与计算

| RSL | Java 表示与规则 |
|---|---|
| `Int`、`BigInt`、`IntN`、`UIntN` | `Long`、`BigInteger`、`Numbers.Fixed`。未定型的整数字面量用 `Numbers.IntLiteral` 保留精确值。计算中需要任意精度时可预先写 `(2 as BigInt) ** 128` |
| `Float`、`Float32`、`Bool`、`Char` | `Double`、`Float`、`Boolean`、`Values.CharValue`。舍入可选 `floor`、`ceil`、`trunc`、`round`，最后一种在中点向偶数舍入 |
| 时间及其他量纲 | `Numbers.Quantity` 保存约分后的分数和量纲。数字后缀 `gt`、`rt`、`s`、`min`、`h` 按游戏刻折算。其他单位写成乘积，如 `2 * wall.s`、`3 * unit.block`、`90 * unit.deg`、`4 * unit.item`、`2 * unit.hz` |
| `Bit`、`Bits<N>` | `Numbers.Bits`。下标 0 为最低位。`addCarry` 返回低位结果和进位组成的二元组 |
| 元组、数组、列表、集合、映射 | `List`、有迭代顺序的 `Set` 和 `Map`。可写 `[1,2,3].filter(even).map(x => x * 2).fold(0, (a,b) => a + b)` |
| 记录、枚举、可选值与结果 | `Eval.Struct`、`Eval.Choice`、`Values.Variant(tag, items, type)` |
| 空间和区间 | `Pos` 与 `Size` 返回 `core.Pos`，尺寸构造时检查正值。位移用 `Eval.Vec`，连续位置用 `Eval.Point`。方向用 `"+X"` 等字符串。`box` 返回 `space.Region`。`Eval.Range.values()` 返回有序整数，时间端点先转整刻 |

`Eval` 处理纯函数和已解析作用域中的表达式。模块导入、实例创建、生成器展开、运行期观测及实体装载由调用方负责。对独立实例使用 `array(n, Body())` 时，展开器需逐项创建实例。纯值的 `array(n, value)` 复用不可变值。`Values.builtin` 对未知名称抛出 `UnsupportedOperationException`，供调用方分派。
