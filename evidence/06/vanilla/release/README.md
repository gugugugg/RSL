# A08 第九版发布包的原版复验

**PASS**。运行 `run-20261228-050022-528` 共完成 56 次生存模式拉杆交互，162 个游戏内检查全部通过。用新目标档案重新编译的两台机器共有 416 格。三个区块卸载并以新对象载入后，含夹具的 427 格方块状态逐格相同。

| 编译入口 | 格数 | 输入蓝图 | 原始编译记录 |
| --- | ---: | --- | --- |
| demo.logic.HalfAdder | 98 | [adder.rsbp](adder.rsbp) | [adder-compile.json](adder-compile.json) |
| demo.logic.Counter | 318 | [counter.rsbp](counter.rsbp) | [counter-compile.json](counter-compile.json) |

两份蓝图均来自 `.lab/ninth release/examples/logic`，目标档案为 `rsl-889f8709-e31b-38d7-816f-c1adaa9a13fd`。编译记录里的 `candidate.rsbp` 是各自输出目录内的原名。归档时已逐字节比对两份蓝图与编译结果、游戏输入，并核对档案内容、设计号与候选号。发布目录的文件路径、大小及修改时间保持不变。

## 运行环境与操作

[原版启动输出](server-output.txt) 仅略去重复进度行。[运行报告](summary.json) 列出实际类路径、功能开关、端口、拉杆、快照和区块记录。[原版 XML](gametest.xml) 记录了 `circuits:lever_reload` 的执行结果。

脚本先在独立 JVM 导出蓝图，再用本机 Minecraft Java 26.4.1 包内的原版服务端和 41 个原包依赖运行 GameTest，均已与原包逐字节比对。游戏进程仅额外加载 `VanillaAcceptance` 测试类及其内部类，未加载 Fabric、RSL 或其他模组。编译选择了 Fabric 目标档案，原版复验只用导出的实际结构。世界独立创建且未发布。服务端列出的数据包包含 `redstone_experiments`，实际启用的功能只有 `minecraft:vanilla` 和 `minecraft:trade_rebalance`，实验红石关闭。

验收程序安装两台机器及夹具，控制离线生存模式玩家的位置与视线，通过 `EmbeddedChannel` 提交空手使用拉杆的原版 `ServerboundUseItemOnPacket`。这是自动化玩家操作。测试函数自行执行下列步骤，输出由电路产生。编译时选择的 Truth、CounterTiming 标识保留在编译记录中。

- [交互记录](interactions.json) 的每次命中都对应报告中的拉杆坐标，状态确实翻转。按游戏时间核对 [690 行波形](waveform.tsv)，输入强度与操作一致。排除绝对游戏时间后，各行均与[早先一次原版波形](../waveform.tsv)一致。
- 半加器按 `00 → 10 → 11 → 01 → 11` 驱动。复核每组第 40 至 44 gt 及重载前后共 29 个采样点。和位按异或、进位按与运算，红石强度大于零记作真。
- 每次读数由 `count0` 至 `count3` 从低位到高位拼回。按实际 `clk` 上升沿取样，复位为高则清零，否则加一并对 16 取余。23 个上升沿各自第 8 至 11 gt 的 92 个读数均正确，包含 15 回到 0。
- 计数 3 时撤票，区块 (64,64)、(66,64)、(67,64) 均退出内存并停止推进。重新加载后立即及稳定时均保持 3。[卸载前](before.json) 和 [重载后](after.json) 按坐标核对完整方块状态。接下来计数到 4，同步复位回 0，最后一次时钟连续高电平 30 gt，计数只增至 1，并保持至试验结束。
- [独立复核结果](verification.json) 逐沿列出相对刻、复位、沿上读数与随后有效窗口的值。其复核统计与游戏报告的检查数分开计算。

## 从仓库根目录复跑

使用 PowerShell 7 和 JDK 25，设置 `JAVA_HOME` 指向 JDK。本次采用 Temurin 25.0.2+10。以下命令为每次复跑创建新的编译目录。原版脚本再创建独立的游戏目录。

```powershell
$release = (Resolve-Path -LiteralPath '.lab/ninth release').Path
$project = Join-Path $release 'examples/logic'
$dir = (New-Item -ItemType Directory -Path ('.lab/vanilla-release-' + [guid]::NewGuid().ToString('N'))).FullName
foreach ($p in @(@('adder','Truth','demo.logic.HalfAdder'),@('counter','CounterTiming','demo.logic.Counter'))) {
    $file = Join-Path $dir ($p[0] + '-request.json')
    @{project=$project; entry=$p[2]; test=$p[1]; out=(Join-Path $dir $p[0])} |
        ConvertTo-Json | Set-Content -LiteralPath $file -Encoding utf8NoBOM
    & "$env:JAVA_HOME/bin/java.exe" '-Dfile.encoding=UTF-8' "-Djava.io.tmpdir=$dir" `
        "-Drsl.home=$release" "-Drsl.library=$release/library" -cp "$release/tools/lib/*" `
        dev.rsl.tools.Main api design_compile "@$file" --json
    if ($LASTEXITCODE) { throw '编译失败' }
}
& ./scripts/vanilla/Run-Vanilla.ps1 -Adder "$dir/adder/candidate.rsbp" `
    -Counter "$dir/counter/candidate.rsbp" -ServerJar .lab/server.jar -JavaHome $env:JAVA_HOME
```

[运行脚本](../../../../scripts/vanilla/Run-Vanilla.ps1) 的游戏进程使用 `java -Djava.awt.headless=true -Xmx2G -cp "test;server.jar;lib/*" VanillaAcceptance`。交互及区块检查见 [VanillaAcceptance.java](../../../../scripts/vanilla/VanillaAcceptance.java)。本次仅保留复验所需的蓝图及记录，未重复归档世界或运行库。
