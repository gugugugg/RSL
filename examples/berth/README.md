# 隔水传信

岸上的中继器延时 1rt，船上的中继器延时 2rt。两站之间用红石粉自动接线。修改 [berth.rsl](src/berth.rsl) 中的 `clearance` 可以改变两站最小间距。

在发行包根目录打开 PowerShell 7，编译并冻结测试。

```powershell
$project = (Resolve-Path examples/berth).Path
$c = .\rsl.bat compile --project $project --test Crossing --json | ConvertFrom-Json
$c | Select-Object status, semanticRevision, candidateId, specId
$c.obligations.measurements | Where-Object kind -eq portOffset |
    Select-Object sourcePath, destinationPath, axis, measuredValue
```

`portOffset` 量的是两个接触格沿指定方向的有向距离。要求 Y、Z 相同，X 至少相隔 4 格。岸上出口在 X=2，船的候选起点 X=5 只隔 3 格。默认布局选中 X=6，两个接触格中间留出 3 格，`connect … auto` 用这 3 格接线。

按[引擎准备步骤](../../docs/engine.md)准备本地依赖后，用刚冻结的规格测试。

```powershell
$r = .\rsl.bat test --project $project --blueprint $c.blueprint --spec $c.specId --offline --json | ConvertFrom-Json
$r | Select-Object status, runId, specId, report
$r.assertions
```

`Crossing` 先检查两端都处于低电平，在第 0gt 拉高岸上输入，要求船上的第一次上升沿出现在第 6gt 的 `pre` 采样。第 11gt 拉低输入，第 21gt 再检查两端都已回落。

把最小距离改为 6 格，再看蓝图中的接触格和材料数。

```powershell
$params = Join-Path $project 'clearance.json'
'{"clearance":6}' | Set-Content -LiteralPath $params -Encoding utf8NoBOM
$wide = .\rsl.bat compile --project $project --test Crossing --parameters "@$params" --json | ConvertFrom-Json
$wide.obligations.measurements | Where-Object kind -eq portOffset | Select-Object axis, measuredValue
$wide | Select-Object cells, counts, specId
```

这个工程不需要外部元件包。复制为新工程时，一起保留 [rsl.toml](rsl.toml) 中的 `semanticRevision` 和 [rsl.lock](rsl.lock)。两个文件采用 `rsl-1.0-draft.3`。旧工程可以先用 `api lock_preview --project <旧目录> --semanticRevision rsl-1.0-draft.3` 查看依赖、同名声明和已有绑定，再用 `api lock_update --project <旧目录> --semanticRevision rsl-1.0-draft.3 --out <新目录>` 生成副本。到新目录重新编译并冻结验收，旧工程和旧判定仍在原处。
