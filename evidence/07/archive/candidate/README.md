# 助手修订进入个人库

从本地助手的实际运行记录取出修订后的 [TwinDelay](candidate.rsbp)、[验收规范](scenario.json)、[原生报告](report.json)和[观测](observations.json)。在独立目录复制同一版官方库和原工程，所有保存、提升、锁定操作都指向该目录。

- `candidate_save` 保存修订 `candidate-c73c2d4b-1e3c-47ba-b255-99a0e0d7da06`。唯一修改为 `b.tail` 从 3rt 降为 2rt。[记录](verification.json) 中的物理差异来自两份蓝图，和助手提交的补丁一致。
- 保存后，普通检索命中 0 条。开启 `includeCandidates`，以 `Signal<Bool>` 接口、机器类型和体积上限 24 检索，命中 1 张[卡片](card.json)。上限为 23 时命中 0 条。消费工程此时提示缺少依赖。
- 显式调用 `library_promote` 后，普通检索命中 1 条个人库记录。[提升记录](promotion.json) 标出在个人副本中公开的唯一入口，原工程和候选源码保持原样。蓝图、档案、冻结规范、补丁、助手修复详情、报告和观测均与上游文件逐字节一致。
- [消费工程](panel.rsl) 在[依赖锁](rsl.lock)里选择个人包和传递依赖的官方标准库。导入并实例化 `kit.TwinDelay` 后编译为 16 格，方块和状态差异为 0，四个端口的类型、方向和坐标一致。

原生运行 `run-a78b3130-56c8-4252-a2d7-2231f1df65de` 的 7 项检查全部通过，两路首次上升都是 8gt。用保存的观测重新求值时，新判定器将原始场地观测放入 `environment.site`，空的 `assumptions` 从数组变为对象。其他报告字段均相同。消费工程另有新候选号，其结论为静态编译与物理比对通过。

## 复验

只用归档中的父子候选即可离线复核差异和两次判定。工程根目录执行以下命令。[父候选](parent/report.json) 的两路首次上升为 8gt、10gt，检测到超时，退出码为 1。修复后的两路均为 8gt，退出码为 0。

```powershell
$dir = 'evidence/07/archive/candidate'
.\rsl.bat diff "$dir/parent/candidate.rsbp" "$dir/candidate.rsbp" --json
.\rsl.bat test --blueprint "$dir/parent/candidate.rsbp" --report "$dir/parent/report.json" --json
.\rsl.bat test --blueprint "$dir/candidate.rsbp" --report "$dir/report.json" --json
```

保留本地助手工作区时，在工程根目录用 JDK 25 和本地安装的工具运行。脚本在指定的全新目录建立独立库与消费工程，输出核对结果。

```powershell
$dest = ".lab/review-$([guid]::NewGuid().ToString('N'))"
java -cp 'rsl-tools/build/install/rsl/lib/*' evidence/07/archive/candidate/CandidateReview.java .lab/local-ai01/verification.json $dest
Get-Content "$dest/verification.json"
```
