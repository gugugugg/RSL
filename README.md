![RSL 红石语言](.github/assets/rsl-banner.svg)

<p align="center">
  <a href="https://github.com/gugugugg/RSL/releases/tag/v1.3"><strong>下载稳定版</strong></a> ·
  <a href="https://github.com/gugugugg/RSL/releases/tag/v1.5-preview.1">v1.5 预览版</a> ·
  <a href="docs/README.md">文档</a> ·
  <a href="examples/README.md">示例</a> ·
  <a href="docs/mcp.md">MCP</a> ·
  <a href="CONTRIBUTING.md">参与开发</a> ·
  <a href="LICENSE">MIT</a>
</p>

**RSL 是一门为 Minecraft Java 版设计的红石编程语言。** 你可以用代码搭建机器，声明输入和预期输出，再让 Minecraft 在独立世界里逐刻运行。遇到延迟或接线问题，可以从出错的信号追到方块，再追到源码。

**[下载 v1.5 预览工具包](https://github.com/gugugugg/RSL/releases/download/v1.5-preview.1/RSL-0.1.0-v1.5-preview.1.zip)**　安装可选的[电路预检组件](docs/circuit-preview.md)后，可以先在本机找出迟到的信号，再用原版验收。分享工程时可选[兼容包或紧凑包](docs/packages.md)。[查看实测结果](docs/design/v1.5-implementation.md)

## 写一条延时线

下面的 [RSL 元件](examples/twin/src/twin.rsl)把两只中继器放在一排石头上。第一只固定为 2 红石刻，第二只由参数 `tail` 控制。

```
redstone Track(tail: Duration = 2rt) {
    place Bed(4) as bed at (0, 0, 0)
    bed[0, 1, 0] = mc.redstone_wire
    bed[1, 1, 0] = repeater(output = +X, delay = 2rt)
    bed[2, 1, 0] = repeater(output = +X, delay = tail)
    bed[3, 1, 0] = mc.redstone_wire
}
```

[双路延时线示例](examples/twin/src/twin.rsl#L25-L32)把它用了两次。A 路在第 8 游戏刻亮起，B 路迟了两刻。用下面的命令找出是哪个方块造成的。

1. 安装 **JDK 25**，解压上面的 v1.5 工具包。以下示例也适用于 [v1.3 稳定版](https://github.com/gugugugg/RSL/releases/download/v1.3/RSL-0.1.0-v1.3.zip)。
2. 在解压目录打开 PowerShell 7.2 或更新版本，运行以下命令。编译和定位都可以离线完成。

```powershell
$b = .\rsl.bat compile --project examples/twin --test Timing --json | ConvertFrom-Json -AsHashtable
.\rsl.bat locate $b.blueprint --instance b.path.bed --pos 2,1,0
```

结果指向 `src/twin.rsl` 第 27 行的 `b.tail`。把 `3rt` 改成 `2rt` 后，两路就能同时亮起。[查看原始信号与修复记录](docs/v13.md) · [运行自己的测试](docs/guide.md)

## 选择工作方式

| 目标 | 从这里开始 |
| --- | --- |
| 用 AI 设计和调试机器 | 让外部客户端在工具包目录启动 `rsl.bat mcp`。[连接配置与调用示例](docs/mcp.md) |
| 编写和组合元件 | [语言教程](docs/language.md) · [19 个示例工程](examples/README.md) |
| 跑原版试验或投影施工 | [准备 Minecraft 26.4.1 和 Fabric](docs/engine.md) · [投影与施工](docs/build.md) |
| 检查接线与延时 | [电路预检](docs/circuit-preview.md) · [回看原版信号](docs/history.md) |
| 预演 16 位机器和编写处理器程序 | [逐拍调试](docs/v14.md) · [R16 源码](examples/r16/src/R16.rsl) |

## 在原版世界里试玩

| [![帆船灯阵](.github/assets/worlds/sail.png)](.github/WORLDS.md) | [![刷铁机的寝室和水台](.github/assets/worlds/iron.png)](.github/WORLDS.md) | [![仓库顶层的货道](.github/assets/worlds/store.png)](.github/WORLDS.md) |
| :---: | :---: | :---: |
| 25,600 盏灯的图形处理器 | 64 单元刷铁机 | 整单出货的智能仓储 |

**[下载六个世界](https://github.com/gugugugg/RSL/releases/download/v1.4-preview.1/RSL-six-machines-26.4.1.zip)** · [查看实拍与操作指南](.github/WORLDS.md)

用 Minecraft Java 版 26.4.1 打开 `G32-Sail`，向下看就能看到帆船。体验包还包括深采场、数列处理器和双船游戏。六个存档都能在原版单人模式下运行，无需安装 RSL。

## 开发与许可

`master` 跟随预览版开发。[从源码构建](CONTRIBUTING.md) · [设计与历次实测](docs/design/README.md) · [报告问题](https://github.com/gugugugg/RSL/issues/new/choose)

RSL 采用 [MIT 许可证](LICENSE)。[第三方组件许可](docs/LICENSES.md)
