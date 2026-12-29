# 0.1.0 标准库增量复核

[静态结果](release.json)覆盖 24 张发行卡片。使用发行版工具、编译器和核心 JAR，分别加载开发档案与发行档案，按原参数编译。24 个设计编号与[开发记录](report.json)一致，24 份发行蓝图均可完整回读。按引用关系统一每次生成的候选编号（含 Cascade 的布局候选），再排除档案编号，所有蓝图字段和 3 份包内测试计划均一致。

发行档案 `rsl-889f8709-e31b-38d7-816f-c1adaa9a13fd` 中 `rsl_probe` 从 `0.1.0-dev` 更新到 `0.1.0`，并登记 `dev_rsl_rsl-core=0.1.0`。其余档案内容与开发版一致。结论为 `STATIC_OK`。原生实测仍归属开发档案，本次没有启动游戏、模型或 Gradle。

在工程根目录运行 `pwsh -File evidence/07/library/Check-Release.ps1 -Release '.lab/eighth release'`，也可指定相同版本的解压目录。脚本只复制工具 JAR、标准库和 Twin 工程清单、依赖锁及档案，独立输出至 `.lab/library-release-<随机编号>`。
