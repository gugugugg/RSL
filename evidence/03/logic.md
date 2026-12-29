# 端口、综合与时序实测

## 原版结果

[逐候选复核](logic-review.json) 中的五套电路都由 `RslCompiler` 从各目录的 `source.rsl` 编译。它们共含 15,065 格实物，原版玩家发出 63 次有效杠杆交互，3,327 个预定检查点全部通过。独立复算从波形中的实际输入重新计算期望值，检查 3,713 个有效输出边界。预定检查和复算覆盖范围有交集，两者不累加。

| 样例 | 方块数 | 杠杆操作 | 预定检查 | 独立复算 | 覆盖 |
|---|---:|---:|---:|---:|---|
| [Gates](gates/source.rsl) | 2,878 | 7 | 40 | 115 | 三个输入共八种组合，扩位加法、比较和选择 |
| [AddCarry](addcarry/source.rsl) | 4,300 | 15 | 80 | 237 | 两个两位无符号数共 16 种组合，扩位、截断、饱和和独立进位 |
| [Register](register/source.rsl) | 1,399 | 17 | 1,143 | 1,289 | 六次上升沿，置位、清零、同步复位、原值保持 |
| [StatePair](state/source.rsl) | 6,474 | 16 | 2,010 | 2,003 | 七次上升沿，旧值读取、进位、回绕和同步复位 |
| [Pair](quasi/source.rsl) | 14 | 8 | 54 | 69 | 手动选择准连接实现，原朝向与镜像各一套，两侧独立激励 |

通用组合阵列把公共表达式归并成共享的与非门。每一路沿 Z 轴分支，出线经独立中继器与上跨桥接到目标门。加法按低位到高位传递进位。`Gates` 每组输入检查第 58 至 62gt，`AddCarry` 每组检查第 108 至 112gt。两者都读取了实际输入和所有输出位。

通用状态综合先读取铜灯旧值，组合网络计算下一值，用两者的异或控制边沿脉冲是否切换铜灯。单寄存器在实际时钟上升沿后第 10gt 改变输出，样例要求第 12gt 有效，周期 200gt。双寄存器样例要求第 14gt 有效，周期 300gt。在 [双寄存器波形](state/waveform.tsv) 的第 300gt，原值为 01，第 310gt 为 00，第 312gt 达到 10，第 314gt 进入有效窗口。中间值保留在波形中。复算逐刻核对建立、保持、最短高低电平、周期、全部有效窗口与末次边沿后的保持。

[四位计数器](counter/clock-review.md) 采用独立的并行进位模板，四位输出在第 8gt 有效，周期 12gt。以上通用状态网络采用各自源码里的宽时序契约。专用模板覆盖 1 至 4 位的指定复位和递增表达式。

[准连接测试](quasi/waveform.tsv) 同时观测原方向和镜像活塞。`p.direct` 与 `q.direct` 记录本体直接受电，整个正式记录中均为零。`.above` 记录正上方格的受电，`.head` 核对沿实际朝向的活塞头。`p` 与 `q` 在活塞稳定时记录伸出状态，运动占位期间记作 -1。第一次试跑在收回时试读运动方块的红石粉属性而中止，原始记录留在 [首次试跑](quasi/first-attempt/summary.json)。修正观察器后使用相同机器与激励重新跑完。本次验证只覆盖这两个摆法和这个目标版本。

[第二批重放](replay.json) 使用另外五个新世界。去掉绝对世界时间 `gameTime` 后，两批的 6,602 行记录逐行相同，保留了相对时刻 `gt`、所有输入输出以及运动中的过渡状态。各样例目录的 `replay-waveform.tsv` 和 `replay-gametest.xml` 来自第二批，表中的统计只计首批正式通过的结果。

## 编译器正反例

[结果](contracts/results.json) 包含 45 份完整源程序和四项窗口传输。49 项均与期望一致。可以从每条记录的 `source` 定位对应输入，`actual` 给出生成结果或诊断。

* 手工 `wire` 按轴向展开，检查支撑、折回、具名线路紧邻和首格强度 15 时的可达长度。`bind` 给已有格位命名，六格线路加六格底座仍为 12 格。`connect` 检查方向、位宽、介质、实际接收针脚的重复驱动，并把总线切片按所选位序展开。镜像后低位保持原编号。
* 接口选择先核对接触面、物理占用、目标注册表、声明的环境和时序条件。自动选择时，七格实物的 3×2×3 方案优先。限制在 4×2×1 的区域时，改用八格的窄形方案。显式 `using` 固定实现。不同外形和拒绝原因保留在 `implementations` 中。额外环境谓词仍需对应场地实测。
* 逻辑检查覆盖扩位、切片、常量越界、乘法生成、无驱动、多驱动、组合环、未同步跨时钟域、时钟窗口及脉宽。用 [脉冲与时钟不匹配](contracts/clockPulse.rsl) 和 [跨域读取](contracts/clockCrossing.rsl) 区分端口载荷错误和同步错误。
* 四项传输使用上游保证窗口 [104, 107]。接收端若要求提前 2gt 稳定，104gt 采样会失败，106gt 且无需后续保持时通过。增加 1gt 最迟布线延迟后建立不足，要求再保持 2gt 则超过上游保证范围。

## 复查方式

Java 25 与 PowerShell 7 下，在工程根目录运行以下命令。GameTest 使用本地原版 26.4.1 服务端发行包，每次在 `.lab/vanilla-dev` 下新建隔离世界。可用 `-Cases gates,addcarry` 只重放某几套。运行结果写到该批次的 `replay.json`，并逐行比较去掉绝对世界时刻后的完整波形。

```powershell
./scripts/vanilla/Run-Logic.ps1 -ServerJar .lab/server.jar
```

原版测试类 [LogicAcceptance.java](LogicAcceptance.java) 与 [QuasiAcceptance.java](quasi/QuasiAcceptance.java) 仅依赖原版和发行包内的库。测试先安装导出的方块与杠杆，随后通过内存连接让生存模式的测试玩家到达操作点、确认位置、射线命中，再提交原版交互包。每次点击前后都读回杠杆和输入粉，输出仅观察。各目录的 `interactions.json`、`summary.json`、`gametest.xml`、`server-output.txt`、`waveform.tsv` 保留事件、结果和逐刻信号。这里的玩家操作由程序发包，未采集真人手动游玩。

确认编译器代码与归档机器一致时，将编译好的 core、compiler 与 Gson 放进环境变量 `RSL_CP` 指定的类路径后运行以下命令。

```powershell
$classes = '.lab/logic-review'
javac --release 25 -encoding UTF-8 -proc:none -cp $env:RSL_CP -d $classes evidence/03/ReviewLogic.java evidence/03/contracts/ContractReview.java
java -cp "$classes;$env:RSL_CP" ReviewLogic
java -cp "$classes;$env:RSL_CP" ContractReview evidence/03/contracts
```

[ReviewLogic.java](ReviewLogic.java) 从同一份目标配置和源码重新编译，逐一核对设计标识、方块及其属性、端口和原版装配内容。它还检查时间戳连续性、动作与实际输入是否一致，并从实际输入重新判定输出。[ContractReview.java](contracts/ContractReview.java) 按 [正反例清单](contracts/spec.json) 检查每条编译结果。

## 当前适用范围

通用门阵列支持布尔运算、常量折叠、共享表达式、无符号加法和乘法、位运算、比较、常量移位、索引、切片与条件选择。物理端口支持单通道、按位展开的总线及有明确方向的双向接线。每个通用存储阵列使用一个上升沿时钟域。缺少同步器的跨域读取会报错，编译器尚未自动构造跨域握手和异步复位。物理时序上界来自所用原语及线路长度的估算，逐刻实测覆盖上述样例和条件。其他门组合、场地和特殊机制仍需各自测量。
