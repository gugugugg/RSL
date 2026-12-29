# R101　同名的方块、物品和标签

独立编译当前 `rsl-core` 和调用整合包 `kit06` 的核心库，两次均与 [13 组归档报告](results.json) 一致。对照共用[六路 Bank 候选](bank/candidate.rsbp)、[静态试验计划](bank/scenario.json)和[原生导出档案](../../calibration/profile/profile.json) `rsl-8575b9a3-66c4-3a99-893e-72ce1c72da02`。变动档案由原档案副本离线生成并重新计算标识。

[原始复现](CatalogOverlap.java)在方块注册表添加一个新标签 `#minecraft:stone`，成员仅有 `minecraft:oak_log`。Bank 使用石头方块，没有使用该标签。旧包把两类引用合并，[原判定](before_stone.json)要求重新编译。现在 `stone-tag` 和 `oak_log-tag` 都是 `COMPATIBLE`，新增项仍列在 `unusedChanges`。

## 如何读结果

[比较器](../../../../rsl-core/src/main/java/dev/rsl/profile/ProfileComparison.java)依据引用所在的注册表和标签前缀判定，保留 `references` 供原工具显示。按注册表查看 `referencesByRegistry`，再到 `usedChanges[].firstUse` 找实际用到它的方块、库存槽、组件或动作。

| 组别 | 变动和实际命中 |
|---|---|
| `same` | 原档案与自身相同，无差异 |
| `used`、`unused`、`both` | 沿用 [Variants.java](../Variants.java)。中继器 `delay` 域去掉 4 会命中 `row[0].path.bed`。橡木原木 `axis` 域去掉 x 始终列为未使用 |
| `bank-only` | 变更石头物品的堆叠上限、石头声音集注册条目、方块标签 `#minecraft:mineable/pickaxe` 和同名物品标签。单独使用 Bank 时四项都未使用 |
| `stone-in-inventory` | 加入原有 [Flint 玩家库存](../../../05/world/inputs/conflict/scenario.json)，只命中 3 号槽使用的石头物品 |
| `pickaxe-in-inventory` | 4 号槽加入铁镐，其默认 `minecraft:tool` 组件用到了已变化的方块标签。同名物品标签仍未使用 |
| `tool-overridden` | 将该铁镐的工具规则覆盖为空列表，只有石头物品仍受影响 |
| `registry-block`、`registry-block-item`、`registry-entity` | 在登记表副本中分别移去同名石头方块、物品、声音集和史莱姆实体类型。Bank 只命中方块。加入库存后再命中物品。换成[史莱姆注入动作](../../../05/testbenches/Entity/scenario.json)时命中方块和实体，声音集在三组里均未命中 |

这些对照只改变指定档案条目与测量计划输入，用于检验依赖分类。它们没有修改服务器注册表或进行游戏内测量。物品的标签引用按已识别组件字段及生效规则读取。任意模组自定义数据内的文本不自动推断为注册名。

## 复核

在工程根目录运行。首项参数是 JDK 25 根目录。第一条命令从本机 Gradle 缓存只读 Gson 2.15.0，可用 `--gson` 指向已有 jar。第二条直接调用工具包的库，令 `$kit` 指向对应工具包目录。

```powershell
$replay = 'evidence/phase1-v12/profile/overlap/replay.py'
python $replay $jdk25
python $replay $jdk25 --kit $kit
```

[复核脚本](replay.py)在 `.lab/phase1-v12/cal/` 下新建独立目录，运行原复现程序、原档案变体生成器和[交叉对照](ScopedUses.java)，再逐个比较完整 JSON 结果。指定工具包时还从 `profile-compare` 命令复测两例，`stone-tag` 返回 0，`both` 返回 3，两个命令的 JSON 均与对应报告一致。
