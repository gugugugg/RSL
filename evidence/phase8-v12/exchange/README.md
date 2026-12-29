# A10　标准库、候选流转和离线交换

## 本次交付

[本轮交换记录](terminal/verification.json)按候选和原规格保留成功与失败。用这两份工程可以分别查看正例和反例。

| 原生记录 | 实测与要求 |
|---|---|
| [七路联锁](terminal/interlock.rsproj) | 首路第 10 游戏刻上升，符合要求。 |
| [提前两刻的验收](terminal/early.rsproj) | 同一台机器要求第 8 刻上升，实测仍为第 10 刻，返回 `TIMING_LATE`。 |

[独立工程组装](terminal/assembly/verification.json)保存三次新试验。[标准库](terminal/catalog.json)和[查询样例](terminal/queries.json)区分候选的兼容性与已有证据。[私有与正式来源](terminal/isolation.json)给出提升候选前后的实际解析结果。[交换格式](terminal/exchange.json)、[缺失依赖](terminal/missing.json)、[现场条件](terminal/world.json)和[分区兼容](terminal/mounts/verification.json)各自保留失败条件。

将七路联锁从 Windows 导入同一台电脑内的隔离 Linux 虚拟机。客机使用最终工具包，启动时关闭网卡，没有挂载宿主目录。按原规格号和旧运行号各启动一次全新的 Minecraft 试验，核对原候选、每次采样和相对事件顺序，见[跨系统记录](linux/verification.json)。游戏资源由本地提供，未装入 `.rsproj`。

在仓库根目录可新建目录复跑组装和交换。使用 Java 25、Python 3、PowerShell 7 和[本机游戏引擎](../../../docs/engine.md)。

```powershell
$kit = (Resolve-Path 'dist/RSL-0.1.0-v1.2-stage8').Path
$run = Join-Path '.lab' ('exchange-' + [guid]::NewGuid().ToString('N'))
python -X utf8 -B evidence/phase8-v12/exercise.py $kit $run exchange workshop mounts
```

## 早期对照

[结果记录](record.json)逐项列出候选、规格、运行号、恢复情况和缺项。[卡片核对](catalog.json)列出所有可构建入口的实参、档案、体积、设计号与候选号。三份离线包可以直接导入新目录。

| 交付包 | 来源及复判结论 |
|---|---|
| [interlock.rsproj](interlock.rsproj) | 新工程七路阵列。原生上升沿为 10 游戏刻，三个断言均通过。 |
| [early.rsproj](early.rsproj) | 使用同一蓝图，把预期改为 8 游戏刻。原生判定失败，诊断为 `TIMING_LATE`，实测仍是 10 游戏刻。 |
| [compound.rsproj](compound.rsproj) | 旧版现场延时工程。选一条成员运行打包，恢复两条成员记录、组报告和原组合规则，组判定通过。 |

### 早期验证范围

- R704 使用 [workshop.rsl](workshop.rsl) 从新工程直接引用延时、选择器、阵列、槽位、轨道、施工、统计环境和传送门。两种参数组合分别构建 652 格和 622 格，跨维度组合为 88 格。54 张卡片覆盖 39 个实体入口和 15 个函数或环境。逐一核对 39 个实体入口的端口、材料和体积。[signal.rsl](signal.rsl) 在七路中只给首路接探针，实际验证上升与断电恢复。
- R705 候选和正式包默认隔离。显式提升 `bench/stand@3.1.0` 后，仅向空库复制该个人包，跨度 6 得到 14 格海晶石。另一个工程中同名同版的泥土包未替换已携带的两层私有依赖。跨度 2 和 11 分别得到 6 格与 24 格海晶石。两种来源被直接同时依赖时返回 `PACKAGE_CONTENT_CONFLICT`。无测试记录的候选覆盖为空。原生通过和失败记录分别按规格回查，异候选及异规格关联均被拒绝。
- R706 [yard.rsl](yard.rsl) 在主世界和下界放置负坐标货场，包含旋转镜像、显式空气、预留空间、非空库存和带速度矿车。两种文件各恢复 28 个物理格、2 个容器和 2 辆矿车。两个预留空间在各自转换清单中逐项列出。[独立读写器](foreign.py) 使用 Python 标准库读取导出物，另写入外部 NBT 及双区域 72 格的负尺寸 Litematic，核对跨 64 位字的调色板索引、定位、库存、朝向、速度与自定义名称。原始样件和回读文件存放在 [formats](formats)。
- R707 将虚构凭据和测试存档放入工程与所选运行副本，解压检查报告、场地、执行记录、观测与压缩事件。三份包在新目录按原运行号重判，结论依次为通过、失败、通过。逐份移除工程源码或传递依赖后可读取与复测，重编缺项指向实际文件。外部底本测试只使用模拟文件核对修订身份，缺失时列出附件位置并阻止复测，放回原始文件后重编保持原规格号。
- [档案复核](profile-comparison.json) 记录了服务端实际档案比对、实体尺寸变更、未使用形状与施工恢复材料的结果。

### 在新工作目录复验早期样件

从工程根目录运行，令 `RSL_HOME` 指向含 `tools/lib`、`library`、`examples` 和运行脚本的交付目录。使用 Java 25 和 Python 3。可以用 `RSL_JAVA` 指定 Java 可执行文件。测试仅写入下方新目录中的临时库、工程、运行与结果。

```powershell
$check = 'evidence/phase8-v12/exchange/checks.py'
$work = Join-Path '.lab/phase8-v12/exchange' ([guid]::NewGuid().ToString('N'))
python -B $check $work replay
python -B $check $work exchange catalog workshop isolation external
```

第一条命令读取已交付的三份包并重新判断历史记录，不启动游戏。第二条从源码和外部样件重新构建。每次复验使用新的 `$work`。原生正反两轮使用 kit2，包内保留各自的编译与执行修订。交付包重判和外部交换使用 kit6。卡片按 kit6 的目标档案重新构建，再使用工作区补齐后的卡片复查。另保留[旧档案下的构建结果](catalog-legacy-profile.json)便于对照。

原生复测需要已配置好的离线运行引擎。下列命令分别按原规格号和旧运行号启动同一候选。两次都应生成新运行号。

```powershell
python -B $check $work retest
```

若要从新工程生成一对全新的正反包，继续在同一工作目录依次执行。

```powershell
python -B $check $work signal failed
python -B $check $work package failures failed-bundle incomplete
```
