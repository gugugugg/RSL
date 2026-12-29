# 六路延时阵列

从第 6 路到第 1 路反序放置。六路一起拉高，每路先经过一个 2rt 的中继器，再经过一个独立的末级。前级 4gt 加末级的延时，得到各路预期接通时间。使用第几路从 1 开始描述，代码下标从 0 开始。

| 参数文件 | 选中下标 | 末级 | 第 1 路 | 第 2 路 | 第 3 路 | 第 4 路 | 第 5 路 | 第 6 路 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| equal.json | 1 | 1rt | 6 | 6 | 6 | 6 | 6 | 6 |
| second.json | 1 | 3rt | 6 | **10** | 6 | 6 | 6 | 6 |
| sixth.json | 5 | 4rt | 6 | 6 | 6 | 6 | 6 | **12** |

表内为原生世界中首次读到高电平的游戏刻。六个输入都是 post(0)，输出都是表中时刻的 pre。三个世界各执行 12 条断言。[源码](src/panel.rsl)中的 `which` 指定下标，`setting` 指定末级档位，`expected` 是独立的测试要求。

## 不启动游戏即可重算

把 `六路延时阵列.zip` 解压到第一阶段工具包根目录，得到与 `rsl.bat` 同级的 `panel`。在该根目录打开 PowerShell 7，使用 JDK 25。

```powershell
foreach ($name in 'equal','second','sixth') {
    $bp = "panel/preview/$name.rsbp"
    $r = .\rsl.bat test --blueprint $bp --report "$bp.files/report.json" --json | ConvertFrom-Json
    $r | Select-Object test,runId,status,assertions,observedEdges
}
```

## 改参数再生成

```powershell
$source = (Resolve-Path 'panel').Path
$folder = Join-Path $source "out/$([guid]::NewGuid().ToString('N'))"
$build = .\rsl.bat compile --project $source --test Measure --testParameters "@$source/sixth.json" --out $folder --json | ConvertFrom-Json
$build | Select-Object entry,cells,parameters,parameterOrigins
```

这里生成 48 格。修改参数后重新编译，原始预览保持不动。要在新的原生世界执行修改后的程序，先按工具包里的 `docs/engine.md` 准备本机引擎，再接着运行。

```powershell
.\rsl.bat test --project $source --blueprint $build.blueprint --spec $build.spec --results "$folder/runs" --offline --json
```
