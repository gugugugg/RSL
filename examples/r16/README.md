# R16 处理器与逐沿预演

[R16.rsl](src/R16.rsl) 定义一颗累加器处理器。8 位 PC 寻址 256 个 16 位程序字，4 位 X 与指令中的低 4 位地址访问同一组 16 个数据字。指令编码和状态变化遵循 R16 指令约定。程序表由 RSL 的 `program` 函数从地址 0 顺序填入，其余位置填零。直接传递完整的 `Array<Bits<16>, 256>` 也可以。

## 命名实现

工程入口是 `machine R16`。`Core` 声明 5 个输入、18 个输出和 `clk` 上升沿的时序契约。`FixedStoreCore` 保存处理器的完整逻辑，通过 `impl FixedStoreCore for Core` 注册。入口把程序表和七个时间参数传给 `Core`，用 `as processor using FixedStoreCore` 选定实现并逐个公开端口。切换程序时只需改变 `image`。

测试体沿用 `dut.pc`、`dut.a` 等端口名。按位展开后共有 135 个引脚。使用 `source_locate(view="logic")` 查实现内部的声明时，实例路径为 `processor`。例如查程序计数器低位时选择 `instance="processor"`、`symbol="pcState"`、`bit=0` 和相应蓝图的 `partId="main"`。

## 复现

在本目录执行，`KIT` 指向已解压的 RSL 工具包，`WORK` 指向保存试验的目录。

```powershell
python -X utf8 verify.py KIT WORK
python -X utf8 verify.py KIT WORK --case sample fib handshake --unit-time 900gt
python -X utf8 verify.py KIT WORK --read 0001
```

第一条命令逐个调用 `logic-preview`。每轮保留新的编号目录，包含独立的 `project`、每个程序的请求与响应、逐沿的 `trace.tsv` 和总表 `coverage.json`。第二条命令用 900gt 做三个程序的额外逻辑预演。第三条命令只复读第 0001 轮。预演的数值覆盖与原版的实际接收时刻、方块和灯组观测分别记录。

命名实现的七个程序合计 160 个时钟沿、148 次提交、2,344 项匹配和 160 次指令报读，覆盖 29 种指令。900gt 的额外逻辑预演合计 81 个时钟沿、70 次提交、1,194 项匹配和 81 次指令报读。

也可以直接运行 RSL。在工程副本的 `profiles` 下放置工具包中的 `examples/twin/profiles/lab-fabric.json`。默认运行六条指令，切换程序时传入测试参数。下面使用第一轮自动准备的副本。

```powershell
& "KIT/rsl.bat" logic-preview bench.r16.Trace --project "WORK/0001/project" --json
& "KIT/rsl.bat" logic-preview bench.r16.Trace --project "WORK/0001/project" --test-parameters "@WORK/0001/fib/parameters.json" --json
```

## 测试程序

[Bench.rsl](src/Bench.rsl) 中的 `Trace` 用同一个时序循环驱动各个程序。每个 `step` 写出这一沿的输入和独立推算的结果。提交地址取上一行期望的 PC，提交指令取该地址的程序字。读写地址、数据、应答和停止状态均由测试体中的 `expect` 检查，`report` 逐沿保留指令读数。脚本按提交使能统计覆盖，等待、复位和停机保持各占一个观察沿。

| choice | 名称 | 检查重点 |
| --- | --- | --- |
| 0 | sample | IN、ST r5、SHL、XOR r5、OUT 0、HALT。输入 13，输出 23。 |
| 1 | fib | 读入 5，依次写出 0、1、1、2、3，在地址 21 停机。 |
| 2 | data | 直接与间接读写、符号扩展、高字节装入、加法进位、减法借位、移出位和逻辑运算。 |
| 3 | branches | 六个条件分支各走跳转和顺序执行两条路径，另走一次无条件跳转。 |
| 4 | ports | 端口 0 至 7 的地址、完整写入字与次数。两次连续向端口 1 写相同数据，端口 7 遇忙延后。 |
| 5 | handshake | 两条连续 IN，第一次长按和更改数据均不重复受理。释放再按后第二次接收 13。停机保持，随后复位重启并读回已清零的 r9。 |
| 6 | wrap | 跳到程序表最后一字，在地址 255 执行 NOP 后从 0 继续取指。 |

[Instructions.rsl](src/Instructions.rsl) 包含算术、分支和端口程序。[Handshake.rsl](src/Handshake.rsl) 包含按键、重启及 PC 回绕。要换成自己的程序，可以在新的测试体中直接使用 `R16(program([53248, 55296, 0]), 1000gt)`，这三个字依次是 IN、OUT 0、HALT。相应的测试体需给出外部输入和预期输出。

## 接口与时序

每次上升沿最多提交一条指令。同步 `reset` 优先清零，HALT 自身提交一次并将 PC 留在原址。保留码 29 至 31 停止执行且不提交。IN 遇到 `request` 时读取 `dataIn`，`ack` 只在受理沿的结果中有效。保持按下期间输入锁保持，必须经过采到低电平的上升沿才能再次应答。`busy` 延迟 IN 与 OUT。`waiting` 表示当前取到 IN 并等待受理。

| 输出 | 读取规则 |
| --- | --- |
| `commit`、`commitPc`、`commitWord` | 使能有效时读取本次已执行的地址和指令。 |
| `pc`、`a`、`c`、`x`、`halted` | 本沿更新后的寄存器与停机状态。 |
| `memRead`、`memWrite`、`memAddr`、`memData` | 按相应使能读取有效地址和读取或写入的数据字。 |
| `portWrite`、`port`、`portData` | 每个使能有效的沿记一次写入，连续同值写入分开记录。 |
| `lamps` | 端口 0 最近一次写入的 16 位锁存值，供灯组连接。 |

处理器和 `Trace` 测试体的 `unitTime` 默认为 1000gt。建立、保持、输出有效、最短周期、最短高电平和最短低电平依次为 2、1、2、6、1、1 个单位，对应元件的 `setupTime`、`holdTime`、`validTime`、`period`、`highTime`、`lowTime`。激励在首沿前或上一沿后 3 个单位设置，读取在上升沿后 2 个单位进行。默认时序下数列程序的测试参数可写成 `{"choice": 1, "unitTime": "1000gt"}`。

## 编译与原版运行

在工具包根目录运行以下命令。已准备 Minecraft 26.4.1 本机引擎时，可以在同一工作目录依次编译、试验、换码、复读。工作目录路径可自选，每个程序使用自己的工程副本。

```powershell
$kit = (Get-Location).Path
$work = Join-Path $kit 'r16-work'
python -B -X utf8 examples/r16/native.py $kit $work sample
python -B -X utf8 examples/r16/native.py $kit $work sample --phase run
python -B -X utf8 examples/r16/native.py $kit $work fib --parent "$work/sample" --phase all
python -B -X utf8 examples/r16/native.py $kit $work handshake --parent "$work/fib" --phase all
python -B -X utf8 examples/r16/native.py $kit $work blind --parent "$work/fib" --phase all
python -B -X utf8 examples/r16/native.py $kit $work sample --phase read
```

`blind` 取用独立测试体 DoublePress，并显式传入 1000gt。它在两次 IN 之间保持按下，释放后输入相同的字，再改变访存地址，连续两次对 0 号端口写相同数据。读回脚本逐个记录实际接收沿和写使能。每次完整运行都包含 3000gt 准备时间及每沿 6000gt。工具 JVM 的默认堆上限为 6 GiB。较长的试次可能生成数 GB 原始观测，读取大文件请用脚本的流式核对。

## 回读一次原版试次

[observe.py](observe.py) 使用随包的 [observations.py](../../scripts/observations.py) 流式读取新档 `history.rsev` 或旧档 `observations.json`（含 gzip 版本）。它只读已有档案，可用于 `sample`、`fib`、`handshake` 和盲例 `DoublePress`。在本目录运行下面的命令，传入该次的编译回执、逻辑预演响应和含原始观测的成员试次目录。

```powershell
python -B -X utf8 observe.py COMPILE.json PREVIEW.json TRIAL_DIRECTORY --out readings.json
```

脚本核对设计、编译器版本、语义修订、目标档案、程序字表、时序和测试参数，并对齐冻结规格的驱动与检查顺序。运行号、候选、规格和计划取自试次档案。`reference` 分列预演和候选的源码修订，预演编号只标识参考记录。

| 结果字段 | 如何回查 |
| --- | --- |
| `edges` | `requestedInputs` 来自预演，`arrival` 来自时钟接点实际由低变高的事件，保留事件序号、时刻和实到输入。`read` 对应试次计划指定的读数边界。 |
| `edges[].read.physicalLights` | 根据输出接点正下方的世界坐标匹配实物灯，按位还原 18 个输出。`lamps` 是端口 0 的 16 盏灯。`outputLampIndex` 和 `lampSampleIndex` 指向原件中的位置与亮灭区间。 |
| `storage`、`edges[].read.registerState` | 用蓝图的存储坐标、实例变换、正文开始时铜灯泡的实测亮灭和后续翻转事件还原寄存器。直接连接的输出逐位与接点读数核对。 |
| `commits`、`acknowledgements`、`memoryWrites`、`portWrites` | 按实际沿和公开使能计数。相邻两沿写入相同值各占一条，保留地址、数据、触发时刻与读数时刻。 |
| `comparison`、`nativeReport` | `MATCH` 表示本次比对范围内的测量与预演相符。差异见 `mismatches`，证据缺项见 `missing`。原版判定单独读取 `nativeReport.status`，时序结论仍以原报告为准。 |
