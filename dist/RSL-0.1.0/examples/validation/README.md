# 测试体样例

在仓库根目录选择一个测试名编译并运行。默认从该测试的 `for` 声明取得被测对象。

```powershell
$project = 'examples/validation'
$compiled = .\rsl.bat compile --project $project --test Inventory --json | ConvertFrom-Json
.\rsl.bat test --project $project --blueprint $compiled.blueprint --spec $compiled.spec --offline
```

| 测试名 | 预期结果 |
|---|---|
| `Inventory` | 两轮分别从空桶开始，投入 4 和 7 颗绿宝石。在限期内达到目标，持续两刻数量不变。清理阶段额外放入的一颗不应影响上一轮测量或下一轮初值 |
| `WrongQuantity` | 实际投入 4 颗却要求 5 颗，限期检查失败 |
| `Ordered` | 同一刻 A 先上升，B 随后上升，下一刻 A 下降。B 的清理动作在采样结束后执行 |
| `ReverseOrder` | 同刻先驱动 B 再驱动 A，顺序断言失败 |
| `Measurement` | 只报告库存 0 和 4，没有通过结论 |
| `Entity` | 注入小型史莱姆后立即在落脚格观测到 1 个实体 |
| `EnvironmentOnly` | 单独检查空世界中两个格位的空气状态，沿用环境的挂载位置 |
| `StructureOnly`、`RedstoneOnly`、`ComponentOnly` | 分别独测结构、红石体和元件体 |

`Shelf` 以桶所在的 `(1,1,0)` 为锚点，经镜像和两级旋转，落在 `Rig` 的 `(6,1,3)`，桶口朝东。按实例局部位置与机器位置查询同一格时，只需一个只读探针。
