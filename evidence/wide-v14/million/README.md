# I2 百万格物理工程

[prepare.py](./prepare.py) 按 [U6 索引](../../../六台机器/U6-通用红石计算机/RSL/index.json) 的顺序读取 74 份原始 `src/layout.rsl`。将每条闭区间按 Y、Z、X 的顺序展开，X 变化最快。将 `mc.*` 改写成等价的无属性 `block("minecraft:…")`，保留其余赋值的显式属性、属性顺序和负坐标。每格都与 [blocks.gz](../../../六台机器/U6-通用红石计算机/RSL/blocks.gz) 的对应原始行比对，同时检查重复坐标。输入由源码生成，基准只用于核对。

生成的普通工程位于 `.lab/wide14/million/project`。唯一入口为 `bench.physical.Unified`，只有一份源码 `src/layout.rsl`，沿用原目标档案，语义修订为 `rsl-1.0-draft.4`。全部赋值位于同一机器坐标系，未声明部署分区。第 4 行起每行一个 `self[x, y, z] = block(...)`。[input.json](./input.json) 保存各原工程对应的新源码行段、方块状态计数和单点修改位置。

## 准备和核验

在仓库根目录执行，Python 3.12 标准库即可。已有输入时直接执行后两条命令。准备脚本保护已存在的工程源码。

```powershell
python -B evidence/wide-v14/million/prepare.py prepare
python -B evidence/wide-v14/million/verify.py --input
python -B evidence/wide-v14/million/verify.py --original
```

2026-12-30 实测结果如下。

| 核验对象 | 读数 |
| --- | --- |
| 74 份原始源码 | 537,587 条赋值，展开 1,365,811 格，逐行匹配基准，坐标无重复 |
| 原 74 份分立蓝图 | 共 6,403 个存储节，核实 1,365,811 个方块来源和 421,491 个显式属性来源，待核验计数 654,318 |
| 合并输入 | 88,869,610 字节，LF 换行。8,820 格含负坐标，包围盒为 (−45, −1, −4) 至 (723, 265, 593) |
| 合并输入按 16³ 统计 | 5,592 个非空节，最多 601 格。此处按位置计数，编译器实际切片数量由编译记录给出 |
| 按原档案复核 | 70 种显式状态，保留 10 种 `unchecked` 方块。合并基线的源码身份为 `unit-29cf211d-0b89-3861-890e-f8483baa78b2` |

## 冷构建和单点改动

两次基线冷构建均只传同一个工程入口，不传 `incrementalFrom`。选用两种内部调度，在相同堆、并发和预算下分别记录实际切片数、最大同时活动片数与格数、峰值内存、整机扫描、回读工作量和端到端耗时。以下命令以各输出目录中的 `candidate.rsbp` 为例。

```powershell
$lab = ".lab/wide14/million"
$tools = "evidence/wide-v14/million"
python -B "$tools/verify.py" "$lab/base-a/candidate.rsbp" --cold "$lab/base-b/candidate.rsbp"
python -B "$tools/prepare.py" edit
python -B "$tools/verify.py" --input --edited
```

只把第 682,909 行坐标 (182, 92, 12) 的 `light_gray_concrete` 替换为 `light_blue_concrete`。两种混凝土在原档案中的项目仅物品标识不同，均无属性。行长不变，预期新源码身份为 `unit-fb13cc07-e546-33f9-bcfa-b8b3722cc5c0`。编辑和还原命令均核对原行，直接修改生成工程，保留 U6 原件。

以 `base-a/candidate.rsbp` 为 `incrementalFrom` 编译修改件，另对修改后的同一工程、同一方案进行完整冷构建。对比该阶段的实际工作量、未受影响区域和总耗时。完成编译后执行以下命令。

```powershell
python -B "$tools/verify.py" "$lab/changed/candidate.rsbp" --edited --cold "$lab/changed-cold/candidate.rsbp"
python -B "$tools/prepare.py" restore
python -B "$tools/verify.py" --input
```

[verify.py](./verify.py) 可单独检查一份归档，省略 `--cold` 即可。读取归档时按 `--edited` 选择基准，无需切换工作区的当前源码。按节独立解码调色板、位压缩模板、实例和补丁，核对唯一部署分区、坐标、规范化后的所有状态、显式属性集合、源码文件、行列、字符区间和来源链。检查全局顺序索引覆盖、语义修订、档案、源码身份、`unchecked` 和分项待核验次数。两份蓝图分别与同一基准逐格比较，再以实际坐标对齐、直接核对规范化物理值。归档核验不计入编译时间。
