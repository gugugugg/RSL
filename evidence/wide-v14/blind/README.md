# W3 与 H4 独立复核

[预先写定的布局、程序与手算](./baseline.md) · [W3 工程源码](./Bend.rsl) · [H4 清单](./turn.asm) · [H4 测试体](./Blind.rsl) · [四次编译与逐沿预演结果](./k10.json)

本次使用 `.lab/wide14/k10` 和修订 `rsl-1.0-draft.4`。先确定输入与手算结果，再看处理器的接口和测试体写法。测试体使用同一份 `R16.rsl`，没有重写控制器。按文末命令在新账本复跑一次，汇总文件仅任务编号和候选编号不同。下表的判读限于静态编译和逻辑预演。

|项目|观察|
|---|---|
|W3 自动连接|回读 46 格，含 29 石、13 粉、4 中继器。总工作量 313，搜索展开 68 次。9 格新增粉和 9 块支撑均在固定区域之外。起段朝 −Z，末段朝 −X。自动路线与手工路线在第二步分开，自动路线在 (9,4,-18) 后连续上坡。入口强度 5，估计 8gt，满足 12gt 上限|
|W3 实物冲突|增加固定玻璃与石基争用 (12,3,-14)，返回 `NO_SOLUTION`，同时指出 `Bend.rsl` 第 37 行及第 4 行|
|W3 搜索中断|原可行输入仅限一次搜索展开。已进入 `expand launch.dst`，返回 `BUDGET_EXHAUSTED`，保留未完成动作|
|W3 附加时限冲突|把延迟上限压到 2gt 后未产生候选。诊断写明实际估计 8gt、上限 2gt，但只归为 `SEARCH_STALLED`。四个固定中继器的 8gt 下界已经足以独立排除这项要求，当前解释没有给出这条证明|
|H4 同字输入及同值写出|18 个上升沿，229 条断言全部匹配，126 条报告，无未达或未解项。受理沿为 2、6、17。沿 7 写 r11，沿 9 从 r11 读回 A51D，沿 10、11、12 各写一次 F7AB，端口依次为 3、0、0。沿 13、14 停机，沿 15 复位，沿 17 接受 003B|

W3 回读采用 [collect.py](./collect.py) 按格位邻接、升降净空、石基、通道朝向、四个中继器的延迟和逐格衰减复查。测试体 `Crossing` 另经 `compile --test Crossing` 冻结。红石粉和中继器的真实连接、实际输入和传播时间仍由原版核实。该例是单网，未覆盖独立异网串扰、机械活动区与强供电反例。

H4 的 `DoublePress` 默认沿间隔 3,600gt，沿后 1,200gt 核查，准备 1,800gt，正文 64,800gt。沿 3、4 用提交和 PC 断言核长按不再消费，同时保存应答读数，两沿应答均为低。复位后从公开输出核实 PC、A、C、X、灯、停机和重新受理。该程序没有在复位后读遍全部存储字。原版输入到达、同机换码格及其余实物一致性需单独复核。

## 复跑

在仓库根目录使用开发包的 `examples/logic-lab` 中的 `rsl.lock` 和 `profiles/lab-fabric.json`，保留工程清单中相同的语言、修订和目标。W3 设工程名 `proof.bend`、入口 `proof.bend.Bend`，在 `src` 中只放 `Bend.rsl`。H4 设工程名 `bench.r16`、入口 `bench.r16.R16`，在 `src` 放 `Blind.rsl` 和 `.lab/wide14/r16/wrapper/w03/src/R16.rsl`。本机已分别保存为下方的 `w3`、`h4`。以下命令可在这些工程上另开目录复查，不启动原版。

```powershell
$lab = (Resolve-Path .lab/wide14/blind).Path
$kit = (Resolve-Path .lab/wide14/k10).Path
$rsl = Join-Path $kit 'rsl.bat'
$dir = New-Item -ItemType Directory -Path (Join-Path $lab ([guid]::NewGuid().ToString('N')))
$env:RSL_LIBRARY = Join-Path $kit 'library'
$env:RSL_STATE_HOME = Join-Path $dir 'state'
$env:RSL_JOBS = Join-Path $dir 'jobs'
'{"work":2000000}' | Set-Content -Encoding utf8NoBOM "$dir/full.json"
'{"work":2000000,"expansions":1}' | Set-Content -Encoding utf8NoBOM "$dir/cut.json"
'{"limit":"2gt"}' | Set-Content -Encoding utf8NoBOM "$dir/short.json"
'{"collide":true}' | Set-Content -Encoding utf8NoBOM "$dir/collide.json"
& $rsl compile --project "$lab/w3" --budget "@$dir/full.json" --json > "$dir/full-compile.json"
$bp = (Get-Content -Raw "$dir/full-compile.json" | ConvertFrom-Json).blueprint
& $rsl read $bp --project "$lab/w3" --full --json > "$dir/read.json"
& $rsl compile --project "$lab/w3" --budget "@$dir/full.json" --parameters "@$dir/short.json" --json > "$dir/short-compile.json"
& $rsl compile --project "$lab/w3" --budget "@$dir/full.json" --parameters "@$dir/collide.json" --json > "$dir/collide-compile.json"
& $rsl compile --project "$lab/w3" --budget "@$dir/cut.json" --json > "$dir/cut-compile.json"
& $rsl logic-preview --project "$lab/h4" --test DoublePress --json > "$dir/h4-preview.json"
python -B evidence/wide-v14/blind/collect.py $dir.FullName > "$dir/result.json"
```
