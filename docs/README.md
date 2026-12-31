# RSL 文档

[仓库首页](../README.md) · [示例索引](../examples/README.md) · [构建与贡献](../CONTRIBUTING.md) · [设计与实测](design/README.md)

这里的教程跟随 `master` 开发。请按工具包版本选择 [v1.5 预览版手册](https://github.com/gugugugg/RSL/blob/v1.5-preview.1/docs/guide.md)、[v1.4 预览版手册](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/docs/guide.md)或 [v1.3 稳定版手册](https://github.com/gugugugg/RSL/blob/v1.3/docs/guide.md)。

## 从一个能复现的问题开始

- **第一次写 RSL**　从[双路延时线](guide.md)开始，把一格中继器定位到源码，再用[语言教程](language.md)组合自己的元件。
- **接入 AI 客户端**　按照 [MCP 配置示例](mcp.md)启动服务，读工程、编译和查询失败信号。模型由客户端自行选择。
- **先看实际读数**　用[随包记录](v13.md)追查晚到两刻的信号。复判已有记录只需要 JDK 25。
- **学习处理器设计**　用 [WordStep 预演](v14.md)逐拍读寄存器，再给 [R16](../examples/r16/README.md)换一个程序。
- **只想试玩**　[六个原版世界](../.github/WORLDS.md)可以直接在 Minecraft Java 版 26.4.1 单人游戏中打开。

## 按任务查找

| 要解决的问题 | 对应手册 |
| --- | --- |
| 怎样描述空间、方块、端口和电路？ | [语言与类型](language.md) · [参数化阵列](stage1.md) · [自动接线](../examples/berth/README.md) |
| 改了接线，如何不开游戏先查看信号？ | [电路预检](circuit-preview.md) · [逐拍逻辑预演](v14.md) |
| 怎么判断延迟、脉冲和事件顺序？ | [时序与观测](timing.md) · [反馈与测试日程](stage2.md) · [测试体示例](../examples/validation/README.md) |
| 怎样让 Minecraft 跑一次新试验？ | [准备本机引擎](engine.md) · [原版电路验收](vanilla.md) · [农场与物流](farm.md) |
| 修改前后是否满足同一组条件？ | [验收与复核](review.md) · [回放与分支](history.md) · [修复与迁移](v13.md) |
| 如何交付或安装机器？ | [蓝图、工程与本地库](packages.md) · [投影和施工](build.md) |
| 如何从程序中调用工具？ | [MCP 工作流](mcp.md) · [工具参数](tools.md) · [Java 和 Python 接口](sdk.md) |

## 选择验证方式

| 操作 | 可以确认 | 需要准备 |
| --- | --- | --- |
| 编译 | 生成了哪些方块，参数从哪一行传入 | JDK 25 和工具包 |
| 逻辑预演 | 每个时钟沿的寄存器变化和逻辑输出 | v1.4 起，支持预演的工程 |
| [电路预检](circuit-preview.md) | 模拟接线后的布尔信号，找出第一个差异 | v1.5 的可选组件、已编译的蓝图和冻结规格 |
| 离线复判 | 已保存的原始观测是否满足指定条件 | 蓝图及匹配的[完整运行目录](history.md) |
| 原版试验 | 实际的信号到达时刻、实体行为与物品流向 | [Minecraft 和 Fabric 环境](engine.md) |

[项目与第三方许可](LICENSES.md)
