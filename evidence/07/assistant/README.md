# A09　从延时故障到重新验收

[本地与云端两次实测](review.json)和[关闭模型后的操作](off/verification.json)使用同一冻结规格 `spec-578d76d9-3b6b-3ff3-a4e8-677edecb861a`。每行包含三次独立的游戏运行。原设计通电时 A 路第 8gt 接通，B 路第 10gt 接通。只允许修改 `b.tail`。改为 2rt 后，原验收中的两路首次上升均为 8gt。

| 入口 | 后端 | 原设计与复现 | 从新世界复测 | 模型请求 |
|---|---|---|---|---:|
| [Python SDK](local/repair.json) | 本地 qwen2.5 | FAIL、FAIL | PASS | 1 |
| [游戏内助手](cloud/repair.json) | 云端 Codex | FAIL、FAIL | PASS | 1 |
| [本地工具](off/state.json) | 关闭模型，按器件档位推导 | FAIL、FAIL | PASS | 0 |

外部代理完成[查库](local/search.json)、[生成](local/generate.json)、[定位](local/locate.json)和修复。错误修订及越权修改均被[拒绝](local/permissions.json)。客户端有[查询](../../02/ui/assistant_search.png)、[生成](../../02/ui/assistant_generate.png)、[故障定位](../../02/ui/assistant_locate.png)、[修复差异](../../02/ui/assistant_repair.png)和[投影](../../02/ui/assistant-projection.png)的对应画面。关闭模型也可[查看波形](../../02/ui/assistant-off-wave.png)和[手动定位](../../02/ui/assistant-off-diagnostic.png)。

在两次模型修复请求中，RSL 给固定说明附加了当前档位 3、实测延迟 10 和期望延迟 8 三个数。模型只提出档位建议。候选生成、原生仿真和是否通过均在本地执行。工程包默认关闭模型。新机器需先由玩家或外部代理写出 RSL，内置面板按已定义的入口生成。

在源码目录执行 `python scripts/archive_assistant.py --read` 可重新核对两个模型批次的请求内容、候选、来源、工作量及六份实测报告，复核过程不调用模型。另见[仅重布故障线](../route-repair/README.md)和[只换授权实现](../implementation/README.md)。
