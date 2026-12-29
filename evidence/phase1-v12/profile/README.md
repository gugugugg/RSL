# R101　档案、使用范围与精确修订

[参照工程](project/src/rack.rsl)调用两只中继器。第二只由测试头选到 4rt。服务器[导出档案](../calibration/profile/profile.json)与[锁文件](project/rsl.lock)用于首次[编译](compile.json)。[候选](candidate.rsbp)中的 manifest 和[测试规格](scenario.json)中冻结的锁与原锁内容一致，语义修订均为 `rsl-1.0-draft.2`。

| 只改档案副本 | 比较结果 | 重编结果 |
| --- | --- | --- |
| [不改](same.json) | 相同且兼容 | 沿用首次结果 |
| [移除中继器 delay 的 4](used.json) | 影响已用方块，要求重编 | [第 7 行第 21 列拒绝](compiled-used.json) |
| [移除橡木原木 axis 的 x](unused.json) | 列为未用变化，兼容 | [新档案和候选号，设计号保持](compiled-unused.json) |
| [同时移除两者](both.json) | 两类分别列出，要求重编 | 仅做比较 |

[标签和资源同名的 13 组对照](overlap/README.md)还检查成员变化与实际读取范围。变体由 Java 代码从原档案派生，只有基线来自游戏导出。

## 离线重现

在源码根目录使用 PowerShell 7 和 JDK 25。`RECOMPILE_REQUIRED` 的退出码为 3。不修改导出的档案或示例工程。

```powershell
$kit = (Resolve-Path 'dist/RSL-0.1.0-v1.2-stage1').Path
$proof = (Resolve-Path 'evidence/phase1-v12/profile').Path
$work = (New-Item -Type Directory -Path ".lab/profiles-$([guid]::NewGuid().ToString('N'))").FullName
$base = "$proof/../calibration/profile/profile.json"
java -cp "$kit/tools/lib/*" "$proof/Variants.java" $base "$work/variants"
& "$kit/rsl.bat" profile-compare "$proof/candidate.rsbp" --compiledProfile $base --profile $base --json
foreach ($key in 'used','unused','both') {
    & "$kit/rsl.bat" profile-compare "$proof/candidate.rsbp" --compiledProfile $base --profile "$work/variants/$key.json" --json
}
foreach ($key in 'used','unused') {
    Copy-Item -LiteralPath "$proof/project" -Destination "$work/$key" -Recurse
    New-Item -Type Directory -Path "$work/$key/profiles" | Out-Null
    Copy-Item -LiteralPath "$work/variants/$key.json" -Destination "$work/$key/profiles/lab-fabric.json"
    & "$kit/rsl.bat" compile --project "$work/$key" --test Arrival --out "$work/result-$key" --json
}
```
