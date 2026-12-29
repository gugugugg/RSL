# 第 3.01–3.04 项语言验证

在仓库根目录使用 PowerShell 7 运行以下命令。

```powershell
pwsh -NoProfile -File evidence/03/language/Run-Language.ps1
```

脚本使用 Java 25。默认从 `JAVA_HOME` 或 Eclipse Adoptium 安装目录找 JDK，从 `rsl-tools/build/install/rsl/lib` 或 Gradle 本地缓存找 Gson 2.15.0。可手工传入 `-JavaHome` 与 `-GsonJar`。脚本直接编译当前源树，在 `.lab/language-recheck` 下写出本次结果，保留本目录内的原始记录。任一结果与断言不符时退出码非零。

| 记录 | 本次结果 | 实际入口 |
|---|---|---|
| [results.tsv](results.tsv) | 102/102 | `LanguageCases.java` 以生产解析器和求值器运行表达式，使用 `sample.rsl` 与 `helpers.rsl` |
| [expansion.tsv](expansion.tsv) | 25/25 | `ExpansionCases.java` 按行生成 `entry.rsl` 中的 `app.Main`，与 `bodies.rsl` 一同交给 `RslCompiler.compile`，使用 TwinDelay 的本地版本档案 |

第 001–073 条覆盖数值、单位、位宽、转换、运算顺序、集合和非法输入。第 074–102 条补充泛型与常量参数、别名、记录、枚举、模式匹配、默认值、跨模块函数、区间和递归。第 013 条把求得的半刻时长交给整刻入口，验证拒绝小数刻。

整机编译有 11 个正例和 14 个反例。正例核对生成方块的位置、材料或数量。显式调用 `lib.Bed(helper())` 使用调用模块的 4，省略参数时使用定义模块的 2。带类型数组在 `generate` 中放置 16 个独立结构，最后一个石头位于 `(1,0,30)`。反例核对诊断内容，记录保留具体文件、行列和触发代码。覆盖只读句柄转传、区域别名、数组元素、隐藏成员、跨模块私有声明、接口缺口、重复放置和完整的递归路径。

这里验证的是编译期求值和物理蓝图展开。当前 `Component<接口>` 对照显式声明的端口名称、方向与类型，时序、形状、环境约束和部署能力由后续实现匹配与原生验证检查。泛型推断覆盖直接参数、集合元素、定长数组长度和位宽，其他情形需要显式实参。求值时按实际分支展开，结果不代表未执行的所有路径均经过静态检查。
