# A05、A06 发行压缩包复验

本轮从 `dist/RSL-0.1.0-v1.2-stage8.zip` 复制到独立目录后解压，原包大小为 7,551,710 字节。逐字节核对了压缩包副本和解压目录中的 134 个清单条目。正式包的 `rsl-tools-0.1.0.jar` 为 377,255 字节。上轮 [terminal-mcp](../release-mcp/README.md) 用的是 376,994 字节的工具包。

## 正式包新开原生世界

[运行索引](results.json)列出 [6 份原生记录](records.zip)。4 份通过，1 份改变输入后的分支失败，1 份提前截断的混堆试验证据不足。全部 6 份再次通过 [MCP 离线重判](rejudge.json)核对，迁移后[复算 3 组父子比较和 1 组物流统计](bundle.json)一致。

### A05 受控矿车

两次均在箱子矿车第 0 槽预置 16 件纸，再定量投放 8 件。满程与截短分别有 50、19 条物流事件，采集无缺口。[物流统计](controlled.json)区分了系统净增、入箱和首次送达。

| 运行号前缀 | 试验 | 入箱 | 系统净增 | 新货首次到箱 | 结论 |
|---|---|---|---|---|---|
| `bc059659` | `Manifest` 193gt | 24 | 8 | 8 | 通过，无在途货物 |
| `dba849d4` | `Truncated` 66gt | 8 | 8 | 0 至 8 | 证据不足，诊断为 `MIXED_HISTORIES` |

### A06 恢复与分支

用 `Crown` 固定晴天与时刻。第 2 刻动作前，两条中继器计划刻还各剩 4 刻，容器里有 15 件和 1 件海晶碎片，另有 5 件紫水晶碎片正在下落。父运行由命令行采集，三个子运行经 MCP 分别请求。各运行推进 53 刻。[父子比较](recovery.json)保留了是否装入快照、前缀与完整历史的比较、分歧位置及原因。

| 运行号前缀 | 运行方式 | 验收 | 关键观测 |
|---|---|---|---|
| `729f0f49` | 原机 | 通过 | 第 6 刻第 11、14 号事件依次调度两路中继器 |
| `331d5959` | 原样恢复 L3 | 通过 | 快照已应用，计划顺序和完整轨迹一致，规格号与修订相同 |
| `3dd72f17` | 改输入 L3 | 断言失败 | 动作前的前缀相同，第 2 刻第 9 号动作首次分歧。端口 `two` 原来降到 0，分支中维持 15 |
| `35cfa556` | 缺状态重跑 L2 | 通过 | 快照副本缺少 `blockTicks`，拒绝应用，按底本重跑后完整轨迹一致 |

## 正式包对上轮记录的复核

使用同包 Python SDK 的 MCP 模式，按原始观测[重新判定 10 份记录](review/rejudge.json)。6 份通过，1 份分支断言失败，1 份截短混堆证据不足，2 份自然组只测量。断言、指标、诊断、未执行和未覆盖项均与原记录一致。[迁移后复算](review/bundle.json)核对 3 组父子比较和 2 组统计，保留第 2 刻的输入分歧和缺少计划刻时的降级原因。

两份自然样本仍用上轮原始记录。试验种子 852 与 853 的脚本玩家各实际参与 1800 刻，产量均为零。这里未补抽或合并自然样本。双端重载的分区、区块状态和传送 UUID 见[上轮现场](../release-mcp/portal.json)。

## 复验入口

在仓库根目录用 PowerShell 7、Python 3.10 以上和 JDK 25 执行。前四条 Python 命令只读取归档。后两条按组进入本机的离线引擎队列。独立复跑时若没有本机排队脚本，可省略命令中的 `$lane`，按[引擎说明](../../../../docs/engine.md)准备离线环境。每次使用新的工作目录，保留上轮数据。

```powershell
$id = [guid]::NewGuid().ToString('N')
$lab = ".lab/phase8-v12/history/$id"
$ev = 'evidence/phase8-v12/history'
$lane = '.lab/phase8-v12/lane.py'
New-Item -ItemType Directory -Path $lab | Out-Null
Copy-Item -LiteralPath 'dist/RSL-0.1.0-v1.2-stage8.zip' -Destination "$lab/dist.zip"
Expand-Archive -LiteralPath "$lab/dist.zip" -DestinationPath "$lab/kit"
$kit = "$lab/kit/RSL-0.1.0-v1.2-stage8"
python -B "$ev/rejudge.py" --release $kit --id "judge-$id" --archive "$ev/release-mcp/records.zip"
python -B "$ev/bundle.py" --release $kit --id "old-$id" --archive "$ev/release-mcp/records.zip"
python -B "$ev/rejudge.py" --release $kit --id "finalJudge-$id" --archive "$ev/final/records.zip"
python -B "$ev/bundle.py" --release $kit --id "finalBundle-$id" --archive "$ev/final/records.zip"
python -B $lane "$ev/mcp_restore.py" --release $kit --id "restore-$id"
python -B $lane "$ev/native.py" --release $kit --id "cart-$id" --sections minecart
```
