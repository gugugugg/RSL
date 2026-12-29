# R108　冻结值表达式复核

这一组核对生成期和试验判定器对同一段纯值代码的处理。复核使用 JDK 25 隔离编译当前源码，经过命令行编译、场景 JSON 序列化和生产求值器重放。

| 输入 | 实测结果 | 原始输出 |
|---|---|---|
| 独立复审的 19 对工程 | 生成侧 19 次都在 (1,0,0) 产生一格石块，试验侧 19 个冻结判据都为真 | [两侧对照](./paired.tsv) · [试验重放](./ReviewValues.txt) |
| 原数值组的 ProbeFx | 33 项通过，包含泛型调用、位组、区间、记录、枚举、集合与元组键 | [ProbeFx.txt](./ProbeFx.txt) |
| 嵌套表达式及采样输入 | 36 项生成与试验对照，14 项模拟输入，共 50 项符合预期 | [DeepValues.txt](./DeepValues.txt) |

## 对照结果

- `tryAs<Int>` 收到字符串、`Some(3)` 或枚举成员时得到 `Err`。枚举的 `_` 标签只匹配该成员。变体分支写作 `Ok(_)` 时忽略载荷。
- 数组、字符串及函数形参的长度可读。位置、尺寸、向量、点及区域在冻结后保留相应的成员访问和运算规则，具名坐标按轴对应。
- 函数修改局部副本时只重建修改路径。嵌套记录、数组、列表、映射及元组保留原实参。保存过的记录同样检查字段范围，写入 4 到 `Int[0..=3]` 被拒绝。
- `map`、`filter` 和 `fold` 传入具名泛型函数时复用静态推断结果。局部变量可遮蔽同名枚举。
- 采样组给求值器提供固定的布尔输入并计数。未选分支读取零次，选中分支读取一次。切换输入后，原本被短路的除零会报错。这些是离线求值结果，未启动游戏。

## 复核

在项目根目录运行

```powershell
python -X utf8 evidence/phase1-v12/frozen-values/recheck.py 'C:\Program Files\Eclipse Adoptium\jdk-25.0.2.10-hotspot'
```

[复核脚本](./recheck.py)编译 core、compiler、sim、tools 四个模块，复用发行目录的 Gson、Error Prone 注解依赖和 [GenerationCases.java](../numbers/GenerationCases.java)。[ProbeFx.java](./ProbeFx.java) 与 [DeepValues.java](./DeepValues.java) 使用 twin 示例目标档案。

两侧工程从 [inputs.json](./inputs.json) 的原始模板、声明和表达式还原，使用[项目配置](./rsl.toml)、[复审锁文件](./rsl.lock)与[校准目标档案](../calibration/profile/profile.json)。脚本对每侧独立执行 `compile`，试验侧附加 `--test Arrival`。[ReviewValues.java](./ReviewValues.java)读取实际输出的 `scenario.json` 并调用 `ValueProgram.evaluate`。每对工程都从源码重新编译，旧锁缺少语义修订的提示保留在编译结果中。

本轮输出位于 `.lab/phase1-v12/frozenvalues/`。复核结束后脚本清除本次创建的临时项目和类文件。
