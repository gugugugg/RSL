# A10　断网虚拟机从工程包复测

**通过。** 在同一台实体电脑上新建无网卡、无共享目录的独立 Linux 虚拟机。把 [twin-pass.rsproj](../twin-pass.rsproj) 导入空目录，外部库为空。包内依赖完备，16 格物理表复编差异为零。用导入的原候选启动全新的 Minecraft 26.4.1 GameTest 服务端，7 项断言全部通过，两个输出均在第 8gt 上升。

| 来源 | 运行号 | 核对结果 |
|---|---|---|
| [包内原报告](old.json) | `run-35d2c674-931a-4311-8674-3950e0689edf` | 归档观测重新求值，与原报告一致 |
| [Windows 解压包](../release/comparison.json) | `run-2378ff6c-79d0-4a34-9991-0965a29a3b7a` | 新世界、空外部库，50 个样本与 16 条事件一致 |
| [Linux 客体](verification.json) | `run-c7924dcf-22d1-4aa2-be0b-bf7efa3c3c93` | 新世界、空外部库，50 个样本与 16 条事件一致 |

三个运行保留同一 `candidateId`、`specId`、`planId`、`designId` 和 `profileId`。导入后另行编译会生成新的候选编号。[复编结果](compile.json)用于[逐格比较](diff.json)，启动游戏时使用的是包内原候选。原始依据包括[导入清单](import.json)、[运行记录](execution.json)、[档案比对](profile-check.json)、[游戏测试 XML](gametest.xml)、[逐刻观测](observations.json)和[判定报告](verdict.json)。

## 隔离条件

宿主为 Windows。客体采用 [QEMU 直接引导 Linux 内核](https://www.qemu.org/docs/master/system/linuxboot.html)的方式，QEMU 11.2.0、[Alpine Linux](https://alpinelinux.org/downloads/) 3.25.1、内核 7.3.9-0-virt、[Temurin](https://adoptium.net/temurin/releases/) 25.0.5.1+2，3 个虚拟处理器、5 GiB 内存。见[启动参数](options01.txt)及[串口摘要](guest.txt)。`-nodefaults -nic none` 下只有回环接口 `lo`。挂载表仅含内存根文件系统、设备、进程及系统接口。

[镜像生成脚本](../../../../scripts/portable/prepare_guest.py)装入系统运行库、Java、本机已有的 51 份引擎依赖、六个工具 JAR、模组及单个工程包。所用工具、模组、工程包和依赖清单均与[最终压缩包](../../release/packaging.json)对应文件逐字节相同。客体没有挂载宿主工程、Gradle 缓存、素材库或玩家存档。测试镜像和游戏文件留在本机，未随工具包分发。

[启动流程](../../../../scripts/portable/guest-init.sh)通过 Java 入口解包、复编、复判并调用 Fabric 服务端。Windows 的 PowerShell 启动器在宿主单独验证。客体报告了缺少 udev、旧 Java 接口弃用和模拟处理器运行较慢的警告。此次核对以游戏刻为准，耗时不计入性能基准。验证范围为不同操作系统和隔离文件系统，未使用第二台物理电脑。

## 复查现有结果

在源码根目录执行以下命令。[复核器](../../../../scripts/portable/review_guest.py)从[原始串口输出](serial01.txt)回读客体返回的数据，逐项核对归档报告、重新采集的事件、样本、判定和运行号。不需要重新启动虚拟机。

```powershell
$result = ".lab/guest-review-$([guid]::NewGuid().ToString('N'))"
python scripts/portable/review_guest.py evidence/07/archive/guest/serial01.txt dist/RSL-0.1.0/examples/twin-pass.rsproj $result
```

重新采集时，在各自的测试目录准备 `guest.tar.gz`、`vmlinuz-virt`、`libgcc.apk`、`libstdc++.apk` 和 `jre.tar.gz`。以 Linux 发行版目录、[已准备的本地引擎](../../../../docs/engine.md)、解压后的 RSL 目录及新镜像路径为四个参数运行 `prepare_guest.py`。在镜像所在目录按上面的启动参数运行 QEMU，将串口指定到新文件，再用复核器比对。
