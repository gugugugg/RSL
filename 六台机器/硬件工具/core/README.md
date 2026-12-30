# R16 / G32 的装配与换码

要直接玩，请选 [U4](../../U4-16位可编程红石CPU/README.md)、[U5](../../U5-红石图形处理器/README.md) 或 [U6](../../U6-通用红石计算机/README.md) 下的体验存档。它们在原版 Minecraft Java 26.4.1 中工作。程序板读火把，CPU 读拉杆，GPU 写红石灯。进入世界后无需运行任何外部工具。

## 从已有蓝图生成新存档

以下命令从仓库根目录运行，使用 Python 3.12、PowerShell 7、JDK 25。放好 26.4.1 官方服务端 `.lab/server.jar`，或者给 `world.py` 加上 `--server 路径` 或 `--engine 已解压的引擎目录`。本机使用的引擎目录见[原版工具说明](../native/README.md)。

```powershell
$工具 = '六台机器/硬件工具/core'
python -X utf8 -B "$工具/world.py" U4 --program sort
python -X utf8 -B "$工具/world.py" U5
python -X utf8 -B "$工具/world.py" U6 --program tide
```

程序会读对应 `RSL/blocks.gz` 和 `装配/map.json`，在隔离的空场装机、写告示牌、复位、验证全部寄存器为零，再把新的单人世界压成 ZIP。输出路径会打印在最后一行，默认放在 `.lab/six/custom` 下。`--out` 可改为自己指定的新目录。程序不会替你操作日常存档。

**装自己的程序**时，保存下面六行到 `sample.asm`。执行 `python -X utf8 -B "$工具/world.py" U4 --program .\sample.asm`，打开新存档后提交 13。左移一位得到 26，与原值逐位异或后输出 23。

```text
IN
ST r5
SHL
XOR r5
OUT 0
HALT
```

可以先从项目根目录用门级快速试机检查这段代码。末尾的 `--trace` 逐条列出已提交指令，输入 13 后输出 `0017`，停在地址 `05`。

```powershell
python -X utf8 -B .\六台机器\快速试机.py U4 .\sample.asm 13 --trace
```

单独解压任一体验存档即可进入游戏。要用脚本，请保留完整的 `六台机器` 目录及内部结构。

程序区接受最多 256 个 16 位字，支持汇编和每行一字的十六进制文本。未使用的槽位填零。可以按[程序板定位表](../rom/程序板说明.md)手动插拔火把。ROM 补丁只改程序位。U5 与 U6 的体验世界还在屏幕上方用 25 个透明屏障替换了同位置的玻璃，避免站立时挡住视线。观景台与电路不接触。游戏内已安装的机器换码前先停钟、拉下复位，完成后单步复位一次。硬件指令和应用约定见[程序目录](../programs/README.md)。

## 重新编译 RSL

每台机器的 `RSL/parts` 都是独立分区，每个分区有自己的 `rsl.toml`、入口和源文件。所有分区**共用原点**，按世界偏移 `(0,16,0)` 合并。区块拆分仅减少编译时内存占用。运行前要装全部分区，单个分区无法独立取指或出图。

```powershell
$包 = 'dist/RSL-0.1.0-v1.3'
$机 = '六台机器/U4-16位可编程红石CPU'
$导出 = '六台机器/硬件工具/rsl_export/export_rsl.py'
python -X utf8 -B $导出 locate "$机/RSL" 235 81 18 --kit $包
python -X utf8 -B $导出 verify "$机/RSL" --kit $包 --against "$机/RSL/blocks.gz"
python -X utf8 -B $导出 rebuild "$机/RSL" --kit $包 --out '.lab/six/new-u4'
python -X utf8 -B "$工具/world.py" U4 --rsl '.lab/six/new-u4'
```

`locate` 接受方块表坐标，例中对应游戏里的 `(235,97,18)`。`verify` 用发行版 BlueprintIO 回读每份蓝图，逐格比对坐标、显式属性和补齐默认值后的状态。`rebuild` 从源码重编，适合改完 RSL 以后生成新目录。要只看某一位锁存器，可查 `装配/registers.txt`；要看所有门，可查 `装配/nodes.txt`。文件的前三列均为方块表坐标。

## 整机工作方式

1. [processor.py](processor.py) 把 CPU 拆成一位门和寄存器。PC 直接给[程序板](../rom/program_rom.py)送八位地址。取回的十六位指令驱动译码、操作数选择、加减、逻辑、跳转和写使能。
2. U5 直接从拉杆收六个坐标与四位命令。U6 将 CPU 的七个外设端口接到同一个[光栅控制器](../raster/raster.py)。它推进边界和线段，向[显示器](../display/panel.py)发出区间写或换帧脉冲。CPU 看到忙信号时保持状态。
3. [net.py](net.py) 合并常量与共享子式。[fabric.py](fabric.py) 用粉线、火把、减法比较器和侧锁中继器实现逻辑。每个数据位有主从两个锁，采样锁先关，提交锁再开。
4. [router.cpp](router.cpp) 在三维格点上安排门的方向和位置，逐网布线，有冲突的网重新搜索。每个格点间距为 6 × 3 × 6。[layout.py](layout.py) 校验输入面、信号方向、交叉和中继器数量。随包 `layouts/*.map.gz` 是三台机器的实物接线。
5. [timing.py](timing.py) 统计每条路径的时延，计入 ROM 译码、锁定、显示器建立时间。[console.py](console.py) 把这些时间变成两相中继器环，提供手动单步和连续运行。`HALT` 冻结处理器，停掉物理时钟还要关闭连续运行杆。
6. [machine.py](machine.py) 连接所有组件并生成原版稀疏方块表。用 RSL 工具生成分区源码、编译和回读。蓝图含告示牌方块，中文牌面在生成可玩存档时写入。

保留布线时，从硬件定义重建 U4 的命令如下。生成的原始块表可以直接对照随包 RSL 蓝图。

```powershell
python -X utf8 -B "$工具/machine.py" u4 '.lab/six/regenerated-u4'
python -X utf8 -B $导出 verify "$机/RSL" --kit $包 --against '.lab/six/regenerated-u4/blocks.txt.gz'
```

重新布线用支持 C++20 的编译器生成 `router.exe`，在本目录调用 `layout.route('u4', output, exe, seed=241)`。U5 同一随机种子，U6 用 77。所用格点数见 `layout.SIZES`。布局变化会改变传播延迟，需按新接线重新生成操作台。

## 连续运行中的输入

提交杆到回执灯、程序计数器和数据寄存器的路径长度不同。连续运行时，提交信号若在同一次采样中途变化，较短的路径会先收到它。[操作台](console.py)里的 `input_lock` 对这根线加了一个侧锁。

时钟从提交相位返回时，末段拐角的脉冲分成两路。直通支路先点亮铜灯，比较器使提交线上的中继器侧锁。延迟支路在本次采样结束后再翻转铜灯，放开中继器。玩家在锁住期间打开提交，等回执亮再关闭，输入就留给下一拍。手动单步也会完整经过两条支路。操作时先设好数据再开提交，保持开关不动直到回执。U5 的图元参数要保持到就绪灯重新亮起。

| 机器 | 从启动到拨提交的间隔 | 从解压副本实际读到 |
| --- | ---: | --- |
| [U4](../../U4-16位可编程红石CPU/装配/boundary.lab) | 842 游戏刻 | 输入 3，接收时 PC 变成 1、A 变成 3，数列程序随后停机 |
| [U5](../../U5-红石图形处理器/装配/boundary.lab) | 516 游戏刻 | 点命令只写入后台 (11,6)，前台全灭 |
| [U6](../../U6-通用红石计算机/装配/boundary.lab) | 950 游戏刻 | 输入 11，接收时 PC 变成 1、A 变成 11，光塔亮第 2 列 |

表中都是时钟运行一拍后再过 12 游戏刻提交。脚本在拨杆前读取侧锁，验证回执没有抢先亮起，再等待真实接收。三个工程的 `RSL/parts/InputLock` 是这部分的源码，与操作台共用原点。各机 `复验/boundary.jsonl.gz` 是原始记录。

## 复验

门级快速试机运行同一个 [Net](net.py)，以时钟边沿更新所有寄存器。原版复验实际放置红石和外设，按公开拉杆、按钮和程序槽操作。两种方式分开记录。

每台机器的 `复验/summary.json` 由原版读数与预期比对后生成。`装配/test.txt` 含初次装机和运行操作，`装配/test.expected.json` 含同一输入的预期状态。`复验/test.jsonl.gz` 保存原始服务端事件。PC、A、X、C、16 个数据字和图形寄存器逐拍读回。显示指令完成后分别扫描后帧锁、前帧锁和每像素中心灯。

```powershell
python -X utf8 -B "$工具/exercise.py" "$机/装配" --check "$机/复验/test.jsonl.gz"
$原版 = '六台机器/硬件工具/native/Run-Native.ps1'
& $原版 -Script "$机/装配/test.txt" -Out '.lab/six/first-u4'
python -X utf8 -B "$工具/exercise.py" "$机/装配" --check '.lab/six/first-u4/events.jsonl'
```

U4 的 `cpu`、U5 的 `sail`、U6 的 `calc`、`bars`、`tide` 是换码或续作。对每个场景使用该机 `test` 生成的初始世界副本，给运行命令加 `-World 存档目录`，核对时加 `--label 场景名`。重放 U4 的玩家交互可使用以下命令。

```powershell
& $原版 -Replay -Pilot -World '.lab/six/first-u4/worlds/R16-Fibonacci' -Script "$机/装配/flight.lab" -Out '.lab/six/flight-u4'
python -X utf8 -B "$工具/exercise.py" "$机/装配" --label resume --check '.lab/six/flight-u4/events.jsonl'
```

用 [运行工具](../native/README.md) 的 `-Replay -Pilot` 会让一个进程内原版测试玩家进入世界副本，检查出生点、伸手距离和输入包。原版记录中可见 `gt` 为本次相对游戏刻数，`gameTime` 为世界时钟。
