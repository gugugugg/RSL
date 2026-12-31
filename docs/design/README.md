# 语言设计与版本档案

[文档首页](../README.md) · [源码构建](../../CONTRIBUTING.md) · [所有发行版](https://github.com/gugugugg/RSL/releases)

## v1.5 预览版

- [发行说明与下载](https://github.com/gugugugg/RSL/releases/tag/v1.5-preview.1)提供含 19 个示例的工具包，电路预检组件可按需安装。
- [实现与验收记录](v1.5-implementation.md)逐项对照设计目标，列出复判、空间、性能和未覆盖范围。实际用法见[电路预检](../circuit-preview.md)。
- [总体方案](v1.5.md)说明从物理蓝图快速预检电路、压缩档案与保留原版复判的做法。
- [接口、验收与复核](v1.5-review.md)列出原型要验证的风险、兼容要求和交付判据。
- [三个技术原型的实测](v1.5-prototype.md)记录独立预检、压缩复判和大电路规模边界。

## v1.4 预览版

- [语言设计](v1.4.md)和[接口与验收条件](acceptance.md)描述逻辑预演、字阵列、时钟和增量编译。
- [处理器教程](../v14.md)从一条重复受理的输入开始，比较逻辑预演与原版实测。
- [开发与实测](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/RSL-v1.4-开发与实测.md)记录了 7 个程序的逻辑预演和 4 个程序的原版复验。部分小工程增量编译仍比完整重建慢，性能验收尚未全部完成。
- [R16 样机与观测](https://github.com/gugugugg/RSL/releases/download/v1.4-preview.1/RSL-v1.4-preview.1-R16-sample.rsproj)可按[离线复判步骤](../v14.md#直接重开-r16-实测档案)读取。[复现材料](https://github.com/gugugugg/RSL/releases/download/v1.4-preview.1/RSL-v1.4-preview.1-evidence.zip)包括对照工具、测量明细与百万格工程输入。

## 早期版本

| 版本 | 设计与实现 | 实测与交付 |
| --- | --- | --- |
| v1.3 稳定版 | [总体设计](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/RSL-总体设计方案-v1.3.md) · [接口与判例](https://github.com/gugugugg/RSL/blob/v1.3/RSL-v1.3-接口与验收.md) | [验收记录](https://github.com/gugugugg/RSL/tree/v1.3/evidence/v1.3) · [发行包](https://github.com/gugugugg/RSL/releases/tag/v1.3) |
| v1.2 | [总体设计](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/RSL-总体设计方案-v1.2.md) · [核心文法](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/RSL-v1.2-核心文法.md) | [第一阶段](https://github.com/gugugugg/RSL/tree/v1.4-preview.1/evidence/phase1-v12) · [第二阶段](https://github.com/gugugugg/RSL/tree/v1.4-preview.1/evidence/phase2-v12) · [第八阶段](https://github.com/gugugugg/RSL/tree/v1.4-preview.1/evidence/phase8-v12) |
| v1.1 与原型 | [设计共识](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/设计共识与待定问题.md) · [总体设计](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/RSL-总体设计方案.md) | [技术原型](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/技术原型实测.md) · [阶段记录](https://github.com/gugugugg/RSL/blob/v1.4-preview.1/阶段验收记录.md) |

## 复现历史实验

[整理前的源码快照](https://github.com/gugugugg/RSL/tree/v1.4-preview.1)保留了[历代发行包和红石工坊](https://github.com/gugugugg/RSL/tree/v1.4-preview.1/dist)、[完整实验目录](https://github.com/gugugugg/RSL/tree/v1.4-preview.1/evidence)、[六台机器的参考材料](https://github.com/gugugugg/RSL/tree/v1.4-preview.1/六台机器)和[早期脚本](https://github.com/gugugugg/RSL/tree/v1.4-preview.1/scripts)。旧报告和标准库卡片中以 `evidence/` 开头的路径均相对于该快照。

若只查一条记录，可以直接打开上面的链接。要执行旧脚本，可从仓库根目录将指定标签检出到并列目录，保留当前分支和未提交的改动。

```powershell
git fetch origin tag v1.4-preview.1
git worktree add --detach ../RSL-archive v1.4-preview.1
Set-Location ../RSL-archive
```

随后按该副本中对应阶段的 README 操作。要复现 v1.3 发行时的编译器，请将命令中的标签改成 `v1.3` 并使用另一个空目录。
