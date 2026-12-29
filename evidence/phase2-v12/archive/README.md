# R207 蓝图与差异复核

在项目根目录或发行包根目录运行。下例把证据目录放在 `evidence/phase2-v12/archive`。第三个参数是已有的工作目录，重放会在其中新建一个 `r207-*` 子目录。

```powershell
$proof = 'evidence/phase2-v12/archive'
$java = (Get-Item 'C:/Program Files/Eclipse Adoptium/jdk-25*/bin/java.exe' | Select-Object -First 1).FullName
$libs = if (Test-Path 'tools/lib') { 'tools/lib/*' } else { 'rsl-tools/build/install/rsl/lib/*' }
python -I "$proof/replay.py" $java $libs (Get-Location).Path
```

重放使用 Python 3.11 以上版本的标准库及 JDK 25。Java 直接运行 `CheckArchive.java`。独立的 Python 读取器先把格式 2 的调色板、压缩下标、模板、实例差异、来源及各附属表还原，按清单的顺序区间合并，再对照 `physical-extract.json`。这份基准摘自原编译的 `ir/physical.json`，保留候选、档案、设计号、分区、格、端口、实体、方块实体与三类位置来源。旧版方块二进制解码沿用 `evidence/07/archive/check_archive.py`。

## 实际输入

- `hold.rsl` 与 `relocate.rsl` 来自 G18 的两份输入。老包为最初归档的格式 1，新包用第二阶段工具在独立工程目录重新编译。两版均应报告箱内 5 块石头从槽 0 移至槽 1。新包还记录了来源变化。
- `space-v1.rsbp` 取自 `evidence/03/space/results/candidate.rsbp`，用于交叉核实旧版负坐标、库存、附属和实体。
- `seam.rsl` 是独立工程，入口为 `archive.check.Seam`，使用 `examples/space` 的目标档案和依赖锁。两个维度各自重复使用同一组局部格，共 54 格、6 个公开端口、7 个实体、6 个方块实体。5 节中有一节只有实体。将 `west.far` 的实参从 3rt 改为 4rt，以 `seam.rsbp` 为上一候选增量编译得到 `tail.rsbp`。

## 检查结果

- `checks.json` 包含两版 G18、逐节对照、真实改参、16 类单独修改以及缺失非目标分节数据时的读取结果。单项修改由 `CheckArchive.java` 从基准蓝图构造，分别检查来源、所有者、状态、显式空气与预留、未定义、端口、实体、方块实体、库存和元数据。
- `compression.json` 按独立压缩条目的原始字节比较。改尾级后 34 个分节数据引用中 33 个保持原字节，只有 `west/-2,-1,-2` 对应的方块模板引用改变。在开头增加一格时，另一分区的绝对列表下标变化，其压缩节仍可复用。
- `replay.json` 汇总独立解码、CLI 及 MCP 工具发现与调用。局部读取以有符号的分节序号为单位，浮点实体按锚点向下取整归属。格式 1 的端口、实体、方块实体是总表，首次定位要读取总表。格式 2 从索引直接定位。对照时，副本被移除另一区的方块实体表，目标节读数及局部差异不变，整包会报出相应文件缺失。

## 查询命令

```powershell
.\rsl.bat read "$proof/seam.rsbp" --part west --section -2,-1,-2 --json
.\rsl.bat diff "$proof/seam.rsbp" "$proof/tail.rsbp" --part west --section -2,-1,-2 --json
.\rsl.bat diff "$proof/hold-v2.rsbp" "$proof/relocate-v2.rsbp" --json
```

不传 `--section` 的 `read` 列出清单、分节索引和缺失的生成信息。`--full` 汇总各节，完整恢复物理条目和来源。整包 `diff` 的 `changes` 包含来源、所有者和元数据，`physicalChanges` 供只核对实物及接口时使用。分节差异只比较选中节的数据。