# 用助手检查机器

## 在游戏里连接本机工具

把工具包解压在本机。例如工具包位于 `F:/RSL-0.1.0`，在 Minecraft 实例的 `config/rsl/assistant.json` 写入以下内容。`cli` 指向本机程序，`project` 指向含 `rsl.toml` 的工程。使用自己的绝对路径。

```json
{
  "cli": "F:/RSL-0.1.0/rsl.bat",
  "project": "F:/RSL-0.1.0/examples/twin",
  "target": "demo.twin.TwinDelay",
  "query": "Lane",
  "test": "Timing",
  "backend": "off"
}
```

1. 先配置[离线引擎](engine.md)。用 `/rsl assistant` 打开面板，输入或核对工程、查询和目标。
2. 点击“查库”，查看 `Lane` 等元件。点击“生成”，根据声明的入口和参数编译机器，执行所选测试。此例首轮会显示 `FAIL`。
3. 点击“定位”，查看 `outB`、第 10 刻边沿和 `b.tail`。点击“波形”查看原始采样。在游戏中可继续手动查看投影。
4. 点击“修复副本”。助手先复现故障，在允许的范围内生成新蓝图，再从新世界执行原测试。通过后可“切换候选”和“预览候选”，对比两份结果。

`off` 模式下，用确定的器件规则计算中继器可调档位。`out/assistant/state.json` 记录本工程的候选和操作结果。`out/candidates` 保存每份蓝图及修改，`out/runs` 保存每次运行。更换模型后端不影响已保存的报告。

## 授权范围

`examples/twin/rsl.toml` 的 `[edit]` 中只开放 `parameters = "b.tail"`。输入不满足测试、轨迹不足、原故障无法复现、多个位置共用同一调整项，均不自动修改机器。补丁绑定工程修订，工具不直接改写用户的 `src`。

| 操作 | 按照哪个声明 | 适用范围 |
|---|---|---|
| `assistant_repair` | `parameters` | 由单个可调整中继器产生的提前或迟到边沿。模型可以建议档位 |
| `assistant_route_repair` | `networks` | `examples/crossbar` 中的 `array16` 和 `alternate16`。每次指定 `X0` 或 `X4`，按原场景重布一条网络 |
| `assistant_impl_repair` | `implementations` | `examples/implementation` 中的显式 `using`。仅替换授权实例的实现，检查接口、其他实例和关联测试 |

后两项由[共用接口](tools.md)单独发起。面板的“修复副本”走第一项。候选没有默认入库权限，只有显式提升后的版本才进入个人库。世界建造另用[游戏内施工权限](build.md)。生成、定位和修复不会替玩家执行建造。

给 `assistant_generate` 传 `spec_id` 或 `spec_from_run` 可以沿用原验收。传新测试时可用 `revision` 指定修订。`assistant_locate` 能用组运行号查看同一候选的失败成员，诊断中有 `memberRunId`。多候选部署按角色选择对应的成员运行。多次搜索、修订和实测若属于同一委托，使用 `root_job_id` 续办并查看 `job_result`。具体选择方式见[验收组教程](stage2.md)。

## 选择模型

- **本地模型**。设置 `RSL_LOCAL_URL` 为本机回环地址上的兼容接口根路径，例如 `http://127.0.0.1:11434/v1`，设置 `RSL_LOCAL_MODEL` 为本机已安装的模型名。早期本地模型示例使用 `qwen2.5:latest`。如需认证，令启动进程从环境读取 `RSL_LOCAL_KEY`。
- **云端模型**。使用已配置的 Codex CLI 时，设置 `RSL_CLOUD_BACKEND=codex`，必要时用 `RSL_CODEX` 指定程序。另一种配置是设置 `RSL_CLOUD_URL`、`RSL_CLOUD_MODEL` 和 `RSL_CLOUD_KEY`，使用 HTTPS 和兼容的聊天接口。
- **语义检索**。`.\rsl.bat search "按物品种类分拣" --project examples/twin --semantic --json` 先按硬条件筛选元件，再对检索词和元件卡片描述应用已安装的本地 `nomic-embed-text:latest`。默认使用回环端口 11434，`RSL_EMBED_PORT` 可调整端口。服务不可用时回到词法检索。

让游戏启动器或外部代理进程继承上面的环境设置。不要把密钥放入工程、蓝图或助手配置。调用本地或云端修复模型时，RSL 在固定任务说明后附上当前档位、观测刻和期望刻三个数。模型返回一个 1 至 4 的档位建议，验证由本机完成。语义检索单独启用，只走本机。生成步骤按工程内已经定义的 RSL 入口工作。若要从新的自然语言要求设计一台机器，可让外部代理编写 RSL，再使用同一组工具编译和测试。

## 外部代理示例

在工具包目录中将 `sdk/python` 加入 `PYTHONPATH`，使用 Python 3.10 或更新版本。

```python
from pathlib import Path
import time
from rsl import Client

project = str(Path("examples/twin").resolve())
with Client() as rsl:
    print(rsl.assistant_search(project, query="Lane")["components"])
    trial = rsl.assistant_generate(project, test="Timing")
    if trial["status"] == "FAIL":
        first = trial["candidates"][0]
        target = dict(blueprint=first["blueprint"], report=first["report"])
        print(rsl.assistant_locate(project, **target)["diagnostics"])
        job = rsl.assistant_repair(project, **target, backend="off",
                                   root_job_id=trial["rootJobId"])
        while not rsl.job_status(job["jobId"], project=project)["done"]:
            time.sleep(0.5)
        state = rsl.job_result(job["jobId"], project=project)
        fixed = state.get("result") or state
        print(fixed["status"], fixed.get("changes"), fixed.get("stopReason"))
```

`backend="off"` 保留本地器件推导。只有需要使用已配置模型时才改成 `local` 或 `cloud`。若希望让支持 MCP 的外部工具调用，使用本机的 `rsl.bat mcp` 作为标准输入输出服务，用原根任务号、工程和相同的状态目录跨连接取回进度。
