# 从一个参数看清实际搭了哪台机器

在解压后的工具包根目录打开 PowerShell 7.2 或更高版本。本节使用 JDK 25，前两节可离线操作。工具版本为 0.1.0，构建标记为 `v1.2-stage8`，语义修订为 `rsl-1.0-draft.2`。工程里的 `language = "1.0"` 选择语言系列。

## 1　选出六路阵列

打开[阵列源码](../examples/bank/src/bank.rsl)。`Bank` 独立构造时默认四路。测试 `FirstLane` 把自己的 `sizeLimit` 传给 `Bank.lanes`，默认三路。每路是独立的 `timing.Lane` 实例，共 8 格，外部只接入第 0 路。测试检查这一条线路的响应。

```powershell
$project = (Resolve-Path 'examples/bank').Path
$work = (New-Item -ItemType Directory -Path "out/bank-$([guid]::NewGuid().ToString('N'))").FullName
$settings = Join-Path $work 'settings.json'
'{"sizeLimit":6}' | Set-Content -LiteralPath $settings -Encoding utf8
.\rsl.bat check --project $project --json | ConvertFrom-Json | Select-Object entry,cells
.\rsl.bat check --project $project --test FirstLane --json | ConvertFrom-Json | Select-Object entry,cells
$checked = .\rsl.bat check src/bank.rsl --project $project --test FirstLane --testParameters "@$settings" --ast --json | ConvertFrom-Json -Depth 100
$checked | Format-List entry,cells,semanticRevision
$checked.ast.'src/bank.rsl'.declarations | Format-Table kind,name
```

三次的格数应依次为 32、24、48。`--testParameters` 给测试形参赋值，`--parameters` 给被测目标形参赋值。目标形参已写在测试头中时，外部同名值也必须与它一致。把 `{"lanes":5}` 作为目标参数和上面的六路测试一起传入，会在测试头处收到 `TARGET_PARAMETER_CONFLICT`。

```powershell
$c = .\rsl.bat compile --project $project --test FirstLane --testParameters "@$settings" --out "$work/six" --json | ConvertFrom-Json
$c | Format-List status,cells,designId,candidateId,specId,profileId
$c.parameters | ConvertTo-Json -Depth 10
$c.parameterOrigins | ConvertTo-Json -Depth 10
$spec = Get-Content -LiteralPath $c.spec -Raw -Encoding utf8 | ConvertFrom-Json -Depth 100
$spec.dependencies.testOrigins | ConvertTo-Json -Depth 10
```

`lanes` 的来源是测试头，`sizeLimit` 可追到参数文件。`tail` 来自机器声明的默认值 `2rt`，记录中的 `Duration` 以游戏刻为单位，分子为 4、分母为 1。`STATIC_OK` 说明生成完成。查看 `pendingChecks` 和 `unchecked` 了解还需运行时核对的要求。

## 2　检查目标档案

```powershell
.\rsl.bat profile-compare $c.blueprint --profile "$project/profiles/lab-fabric.json" --json
```

同一份目标档案应返回 `COMPATIBLE` 且 `identical` 为真。改用另一份真实导出档案时，先看 `usedChanges`、`unusedChanges` 和 `conflicts`。例如，蓝图里中继器使用第 4 挡而新档案只有 1 到 3 挡时，需要重新编译。档案检查只回答已记录的使用范围，不能代替信号实测或现场验证。

## 3　冻结后复测

按[引擎说明](engine.md)准备本机离线引擎。第一条命令在独立世界中按原规格运行。第二条只在原始记录上复判。最后一条从工程的 `out/runs` 找回那次运行的规格并新开世界。

```powershell
$r = .\rsl.bat test --project $project --blueprint $c.blueprint --spec $c.spec --results "$project/out/runs" --offline --json | ConvertFrom-Json
$r | Select-Object runId,status,observedEdges
.\rsl.bat test --blueprint $c.blueprint --report $r.report --json
.\rsl.bat test --project $project --blueprint $c.blueprint --spec-from-run $r.runId --results "$work/retest" --offline --json
```

- 新跑时选一种来源。`--spec` 接冻结的规格文件。`--spec-from-run` 接运行号或运行目录。位置参数 `FirstLane` 从当前工作区绑定新测试，复测六路时应再次传入相同的 `--testParameters`。
- 运行号只在可找到该记录的工程中直接使用。使用自定义输出根时可指定运行目录。在保有冻结记录的当前工程中，使用 `--spec-id` 查回原规格，或使用 `--spec-from-run` 从旧运行查回整组条件。新运行还需指定本次候选。
- `FAIL` 表示观测与本次判据冲突。`ERROR` 表示输入、表达式或执行有误。`INCONCLUSIVE` 表示所需证据还不齐。独立的延时约束若仍待验算，查看 `assertionStatus` 和 `unverifiedRequirements`。纯测量看 `measurementOnly` 和 `metrics`。
- 完整窗口内没有上升沿时，`firstRise(dut.finish) == Ok(None)` 可以成立。缺少必要样本时，查询返回 `Err`，依赖缺口的断言不能靠取反或常量分支通过。`true || ...` 未访问右侧时不引入右侧依赖。
- `HISTORICAL` 只供读取旧档，`historicalStatus` 保留当时的结果。按当前源文件、依赖锁和档案重新生成并运行后，再使用新的报告。

`--ast` 会附加语法树。文法已经能识别的多分区实例映射、并行等待在当前后端仍会给出明确的阶段诊断。用 [工具说明](tools.md) 查错误码与命令入口，用 [SDK 示例](sdk.md) 将检查与编译接入自己的工具。

