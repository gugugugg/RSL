# 字表与同沿读写

在仓库根目录用 JDK 25 构建当前命令行工具，再运行复验。

```powershell
.\gradlew.bat --offline --console=plain :rsl-tools:installDist
python -X utf8 evidence/prototype-v14/words/replay.py
```

已有对应版本的命令行工具可使用 `--rsl` 指定启动文件。脚本在临时副本中使用随附的 [Fabric 目标配置](../logic/profiles/lab-fabric.json)，逐项调用 `logic-preview`。手写期望见 [Tables.rsl](src/Tables.rsl)，本次输出见 [readings.json](readings.json)。

| 测试体 | 核对内容 |
| --- | --- |
| `ReadTable` | 4 位三行表按地址 0、2、3 读取 7、13、9。保持地址 3 改后备输入，第一路变为 4，第二路保持 11 |
| `FiveRows` | 同一组件改为 7 位五行表，第 4 行读出 41，地址 5 读出后备值 67 |
| `Capture` | 初值为 7 的第 0 行同沿写入 9，前两沿依次捕获 7、9。第 2 行同沿清零并请求写入时，捕获旧值 9，行输出为 0 |
| `Narrow` | 1 位地址零扩展后与行号比较。写第 0 行不影响第 2 行，同步复位仍能清空第 2 行 |

随后脚本每次只改一处源码，核对重复写、线路下标、按位写、超宽初值、后备值错宽和越界下标的诊断。错宽后备值放进未选分支时也应报错。四个测试体的 26 条值断言计入逻辑预演，原版试次数为 0。
