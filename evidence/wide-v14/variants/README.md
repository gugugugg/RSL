# H2 字表变体与双实例交换

从仓库根目录运行。将 `KIT` 换成解压的 RSL 工具包目录，`WORK` 换成该工具包独用的工作目录。保留同级的 [prototype-v14](../../prototype-v14/) 作为旧工程与观测读取器的来源。

```powershell
python -X utf8 evidence/wide-v14/variants.py KIT WORK --phase preview
python -X utf8 evidence/wide-v14/variants.py KIT WORK --phase reject
python -X utf8 evidence/wide-v14/variants.py KIT WORK --phase compile --case swap reverse rom bank --work-budget 1000000000
python -X utf8 evidence/wide-v14/variants.py KIT WORK --phase run --case swap reverse rom bank
python -X utf8 evidence/wide-v14/variants.py KIT WORK --phase verify --case swap reverse rom bank
```

`compile` 会先做预演。双实例的两种放置次序都要求 4 个沿、10 项检查，由两个组件共同采样旧值。仅 `run` 启动原版，每次新建试验并自动核对。`verify` 单独复读最近一轮试验。需要验证更多变体时，在编译、运行与复读的命令里追加同一组名字。

| 用例 | 变化及观测 |
| --- | --- |
| `swap`、`reverse` | [Exchange.rsl](Exchange.rsl) 的两颗寄存器共用一条时钟分线，互相采样。只调换两行实例放置语句。左右初值为真、假，4 次上升沿后依次为假真、真假、假真、真假。检查物理实例顺序、各沿到达时的旧值和输入，以及输出有效时的实际读数。 |
| `rom` | [Tables.rsl](../../prototype-v14/words/src/Tables.rsl) 的无状态三行四位表，地址 3 越界时动态后备从 9 改为 4，另一路保持 11。 |
| `deep` | 同一工程将组件改名，设为五行七位，地址 4 读到 41，地址 5 两路各回退到 67、3。 |
| `fresh` | [Palette.rsl](Palette.rsl) 声明六行五位常量，遍历全部八种地址。两个越界地址的两路结果都应为 21、29。 |
| `bank` | 复用 [Bank.rsl](../../prototype-v14/logic/src/Bank.rsl)，同址首两沿读到 7、9，随后经历越界、复位与写入同时请求，逐行读回零。 |
| `narrow` | 三行存储接一位地址，写入行 0 后行 2 保持 13。同步复位沿仍读到旧值 9，行 2 归零。 |

两份旧只读表的工作副本把每次等待延长到 480gt，给物理译码与布线留出稳定时间。窄地址工作副本在末沿补足完整周期。原始工程保留在原处。

`reject` 独立生成每个错误工程，验证错误码及定位到的源码行，包括同一字重复驱动、两时钟分别写不同字、错宽、坏初值、动态和越界下标、窄行号、组合反馈及未选分支的实例化错误。

`WORK/results.json` 按用例指向每阶段的结果目录。每次调用都另留工程、命令及原始输出。原版复读生成的 `observed.json` 记录检查时刻、期望和实测输出。双实例还会保存两侧各自的时钟事件序号与有效时刻，可在该轮的 `report.json` 和 `observations.json` 中回查。
