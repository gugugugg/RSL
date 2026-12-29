# A06 复验记录

目标为 Minecraft Java Edition 26.4.1，档案见 `profile/profile.json`。各运行号的 `gametest.xml` 和 `execution.json` 保存原生执行结果。离线核对与重新采集命令见 [历史回放](../../../docs/history.md)。

| 目录或文件 | 实测结果 |
| --- | --- |
| `baseline`、`resume` | 原始脚本 82 个边界、28 条事件。另一进程从 `pre(2)` 恢复，余下 78 个边界、24 条事件逐一匹配。 |
| `missing`、`profile-mismatch` | 用缺失计划刻表和档案号不符的两份快照触发 L2。两个进程均重新执行完整 82 个边界和 28 条事件。 |
| `swap`、`swap-l2` | 两条待执行计划刻换序。4 gt 的第 5 条事件先调度 B，原始顺序先调度 A。续跑记录保留，新进程从头重跑一致。 |
| `without-swap-l2.json` | 在复验副本中省去 `swap-l2` 目录后调用 `verify`，换序组降至 L1，总结论为 `NOT_VERIFIED`。 |
| `branch`、`branch-origin` | 从相同边界改变 B，执行一次，B 输出在 16 gt 下降。与从头采用新输入的运行对齐。 |
| `branch-post2.json` | 仅复制 `branch/history.rsev` 到单独目录后运行 `show`，可还原 B 从 15 降为 0，漏斗与箱内各有 7 和 1 枚铁锭，冷却为 7。 |
| `relay-input`、`relay` | 编译两个各含 14 块黑曜石的分区。放置与点火后，用原生传送门送达。两个方向分别使用新物品，验证每次穿越前后 UUID 和 3 枚绿宝石一致。 |
| `cross-part.txt` | 在编译输入副本中去掉 `using PortalLink`，编译器在第 32 行拒绝跨维度普通连线。 |

实际传送数据见 `relay/relay.json`。主世界挂点 (2200,88,2200)，下界挂点 (275,88,275)，均为零旋转。25 gt 释放两端区块，556 gt 确认均已卸载，558 gt 恢复方块与实体活动，未重搭门框。重载前后共四次，进入至到达均为 1 gt，窗口 100 gt。下界落点 (276,89,276)，主世界落点 (2201,89,2201)。每次检查目标世界的原生传送门搜索结果、源实体离开原因和目标实体实际落点。未追踪同一物品在冷却后再次返回。

在工程根目录以新运行号复测已编译的双端蓝图。

```powershell
$dir = (New-Item -ItemType Directory ".lab/relay-$([guid]::NewGuid())").FullName
Copy-Item evidence/05/history/relay-input "$dir/input" -Recurse
Copy-Item evidence/05/history/profile/profile.json "$dir/input"
pwsh -File scripts/Run-World.ps1 -Results "$dir/results" -Mode relay -Id relay -InputPath "$dir/input" -Offline
Get-Content "$dir/results/relay/relay.json" -Raw | ConvertFrom-Json -AsHashtable | Select-Object status,transfers
```
