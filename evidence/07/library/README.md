# 7.06 标准库验收

[卡片](../../../library/official/rsl/std/0.1.0/cards.json) · [复核汇总](report.json) · [检查程序](LibraryCheck.java) · [复跑脚本](Run-Library.ps1)

从工程根目录运行 `pwsh -File evidence/07/library/Run-Library.ps1`。脚本使用 JDK 25 和本地 Gson 2.15.0，直接编译核心、编译器、仿真和工具源码。可传 `-JavaHome`、`-GsonJar` 指定路径。输出在 `.lab/library-<随机编号>/results/report.json`。复跑只读已归档的原生记录，无需启动游戏或模型服务。

本次使用 `examples/twin/profiles/lab-fabric.json` 的开发档案 `rsl-e5603aa1-3379-35ed-878c-2d8afa90b799`、Minecraft 26.4.1 和 Fabric。若示例切换到发行档案，脚本从 [02/repair](../../02/repair/profile.json) 读取同编号开发档案复核。新档案的覆盖需另行记录。

## 24 张卡片的核对范围

按原朝向和卡片列出的参数逐张编译。核对入口、源码、初始几何、材料、槽位合计、实体种类及接口。另将半加器、计数器和双路延时的包内测试编译成场景。16 张卡只有 `STATIC_OK`。例如，分类器中的过滤漏斗虽参与过实验，单独的过滤漏斗卡片仍只有静态结果。

另 8 张卡的完整装置可与原生实验的候选对应。逐项比较档案号、分区、挂点、初始与运行范围、含空气和预留的每格坐标与方块状态、实体和方块实体表，以及端口名、类型、方向、分区、坐标和接触面。源码、所有者路径及设计编号可不同。`physical-equivalence` 的 `MATCH` 表示这些物理字段均相符。`referenceStatus`、`referenceCandidateId`、`runId` 和场景条件属于原实测候选。卡片自身并未重新进服运行。

| 卡片 | 可追溯的原生测量 |
| --- | --- |
| TwinDelay | [repair](../../02/repair/report.json) 使用两路都设为 2rt 的修复候选，两路在 8gt 首升。 |
| HalfAdder、Counter | [adder](../../03/adder/report.json) 的 4 组输入共 20 项断言，[counter](../../03/counter/report.json) 的 4 位计数与复位共 85 项断言。 |
| Cascade | [cascade-native](../../04/results/verification.json) 中右路锚点为 x=4，首升为 pre(16gt)。 |
| Array16 | [array16](../../04/results/array16/summary.json) 和 [alternate16](../../04/results/alternate16/summary.json) 各有 288 项无干扰检查通过。加外部电源后两次各失败 18 项，卡片保留两次 FAIL。修复版改动了格位，单独见[阶段四记录](../../04/README.md)。 |
| SlimeSorter | [sort-040009835](../../03/sorter/sorter-check.json) 使用已锁定出口的初装，13 个黏液球进入目标桶，7 个圆石和 5 个泥土走旁路。 |
| SlimeFarm | [A05](../../05/farm/report.json) 包含正常收集、锁漏斗反例、关闭掉落及四个独立自然生成窗口。自然组保留各轮到箱数，不合并成通过结论。 |
| Relay | [relay](../../05/history/relay/relay.json) 记录配对点火后双向传送，卸载重载前后各两个方向，逐次使用新物品。 |

## 查库

`shape` 按 X、Y、Z 的格数书写，分区间用 `+` 连接。宽、高、深上限各取最大分区跨度，体积为各分区包围盒的体积之和。接口版本沿用 RSL 语言版本 1.0，包版本为 0.1.0，目标游戏版本为 26.4.1。条件与接口数组匹配全部指定项。

```powershell
rsl search 半加器 --offline --project examples/twin
rsl search HALFADDER --offline --project examples/twin --interfaces '["Signal<Bool>"]' --maxWidth 9
rsl search 史莱姆农场 --offline --project examples/twin --conditions '["slime chunk","natural spawning"]' --shape 17x10x16 --interfaceVersion 1.0 --packageVersion 0.1.0 --version 26.4.1
```

复跑比较 12 组无模型检索在库和公共工具接口上的结果，另从命令行检查 3 组离线组合。第 13 组库查询使用受控评分回调，先用 `4x2x1` 过滤出三个候选，再令 Bed 排在第一位。这组只验证打分接口和执行顺序。

## 可选的本地语义检索

默认仅按名称、标签、接口和别名查找。显式传入 CLI 的 `--semantic` 或 `library_search` 的 `semantic=true` 时，先应用筛选条件，再调用本机已安装的 `nomic-embed-text:latest`。只连接 `127.0.0.1`，默认端口 11434，可用 `RSL_EMBED_PORT` 指定其他本机端口。没有可用服务或模型时返回普通检索结果和 `LOCAL_EMBEDDING_UNAVAILABLE`。

每次非空检索将查询和符合条件的卡片说明合为一个本机嵌入请求。排序分数由原文字匹配分、非负余弦相似度和相邻汉字对覆盖率相加得到。中文短句“按物品种类分拣”只用本次向量模型时，分类器排第三。加入“物品”和“分拣”两处别名匹配后升到第一。分数用于同一次查询内排序。

[命令行实测](semantic.json) 使用独立回环端口、Ollama 0.40.26 和 CPU，关闭云端功能。先按 `kind=component` 过滤，7 个候选参与评分。查询“sum two binary digits”“separate mixed goods into different bins”和“按物品种类分拣”在默认检索时均无命中，显式启用后首位分别为 HalfAdder、SlimeSorter 和 SlimeSorter。服务记录 3 次嵌入调用。结束测试进程后再用同一端口查询“半加器”，普通检索仍能命中。

准备好本机模型和 PowerShell 7.4 或更高版本后，用下列命令连同离线验收一起复跑。把模型目录换成本机实际目录。[隔离脚本](Check-Embedding.ps1) 只启动和关闭自己的服务进程。

```powershell
pwsh -File evidence/07/library/Run-Library.ps1 -WithEmbedding -ModelRoot 'F:/DevData/Profile/.ollama/models'
```
