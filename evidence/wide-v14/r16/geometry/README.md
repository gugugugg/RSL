# R16 换程序前后的蓝图

[核验记录](result.json) 使用同一份 [R16.rsl](../src/R16.rsl)，时钟单位为 1,000gt。五份候选的 **1,405,780 个非储码方块** 逐格相同，含全部方块状态。CPU 端口、ROM 接线、各节点时序和安装变换也相同。以下统计来自安装前的 `.rsbp`。

|程序|蓝图方块数|储码火把|空槽|相对样例变动的槽位|支撑接触数|
|---|---:|---:|---:|---:|---:|
|样例|1,405,797|17|4,079|0|701,772|
|握手|1,405,815|35|4,061|38|701,790|
|数列完整构建|1,405,861|81|4,015|84|701,836|
|盲例|1,405,811|31|4,065|36|701,786|
|数列增量构建|1,405,861|81|4,015|84|701,836|

盲例以数列完整构建为父件，增加 16 个火把、移除 66 个，合计变动 82 格。数列增量构建以握手为父件，增加 66 个、移除 20 个，合计变动 86 格。该增量构建复用了网格布线路径，方块重用计数为 0。和同一工具包、同一时序参数的数列完整构建比较，全部 1,405,861 格一致。

## 核验方法

1. [geometry.py](../geometry.py) 用[通用分节解码器](../../million/verify.py)还原方块坐标、材料与状态。对每一节去掉经独立核准的储码位后，按坐标排序逐项比较。每个零位必须确实为空，每个一位必须是朝东的墙上红石火把。4096 个槽位的顺序为地址优先，字内从最低位开始。另核对每个已放火把的来源定位。
2. 按[独立程序板](../../../../六台机器/硬件工具/rom/program_rom.py)核准 99,024 个固定方块和 24 个触点。对 PC 的 256 种取值计算逻辑契约中取指部分的 NAND 真值，与程序参数、物理码位逐字核对。[样例、握手和盲例期望字](expected.json)分别对应[样例定义](../src/R16.rsl)、[握手程序](../src/Handshake.rsl)和[预先记录的盲例](../../blind/baseline.md)。数列另读[独立映像](../../../../六台机器/硬件工具/programs/fib.hex)。尾部全部补零。
3. [physical.py](physical.py) 检查红石粉、中继器、比较器下方及墙上火把背面的支撑。从导线接触、台阶和中继器朝向还原组合网格的 615,831 个导体、5,917 个 NAND 门、11,105 个门输入、115 个输出和 348 个反馈端。用输入最低要求和寄存器读出时刻作为边界，核对分支电平、接收端、锁定邻接和逐节点延时。全网最低有效高电平为 1，PC 和 ROM 接线最低为 5。
4. [proof.py](proof.py) 以 4,096 个槽位全装火把的模板计算 32,768 条地址位到数据位的路径。按中继器和火把各 2gt 计，低四位译码最长 72gt，高四位最长 76gt。最迟的 PC 信号在 284gt 到达地址触点，加板内预算 84gt，数据触点预计在 368gt 稳定。这些数值为静态路径核算。原版逐沿读数另由 [observe.py](../observe.py) 复核。

## 复现

在 `evidence/wide-v14/r16` 目录使用 Python 3.10 或更新版本。`KIT` 为工具包路径，`WORK` 和 `OTHER` 为两个新的工作目录。已有五份编译响应及对应蓝图时可直接执行最后一条命令。参数顺序依次为样例、握手、数列完整构建、盲例、数列增量构建。

```powershell
python -B -X utf8 native.py KIT WORK sample --phase compile --unit-time 1000gt
python -B -X utf8 native.py KIT WORK handshake --phase compile --unit-time 1000gt
python -B -X utf8 native.py KIT WORK fib --phase compile --unit-time 1000gt
python -B -X utf8 native.py KIT WORK blind --phase compile --unit-time 1000gt --parent WORK/fib
python -B -X utf8 native.py KIT OTHER fib --phase compile --unit-time 1000gt --parent WORK/handshake
python -B -X utf8 geometry/proof.py WORK/sample/compile.json WORK/handshake/compile.json WORK/fib/compile.json WORK/blind/compile.json OTHER/fib/compile.json --out WORK/geometry.json
```

单份蓝图也能核验。第一条接受编译响应或直接给出 `.rsbp`，追加第二份后会列出各地址的变动掩码。第二条按编译响应定位同一蓝图，额外核对公开接口、实现及验收规格三个时序模型的绑定。

```powershell
python -B -X utf8 geometry.py fib=WORK/fib/compile.json
python -B -X utf8 geometry/physical.py fib=WORK/fib/compile.json
```
