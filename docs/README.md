# 文档索引

`docs/` 存放设计文档，按主题分为三类；带编号的文件名是代码注释与工作流引用的稳定锚点，重命名或移动需同步更新引用。

## 设计与评估

| 文档 | 主题 |
|---|---|
| [01-调研报告.md](01-调研报告.md) | 指纹面梳理、竞品与上游方案调研 |
| [02-架构设计.md](02-架构设计.md) | 模块边界、数据模型、补丁注入点；注：§4 的双 APK 划分是早期规划，当前单 APK 形态以仓库根 README 与 05 §9 为准，配置模型与补丁纪律仍适用 |
| [03-内核构建流水线.md](03-内核构建流水线.md) | 内核分段接力构建：ccache 分片、磁盘预算、踩坑记录与成本分析 |
| [04-开源补丁移植评估.md](04-开源补丁移植评估.md) | 上游补丁（fingerprint-chromium / Cromite / ungoogled-chromium）能力映射与移植处理 |
| [05-移动端UI设计.md](05-移动端UI设计.md) | 控制台信息架构与界面设计；§9 为 `console-java/` 落地现状 |

## 归档记录

以下文档为阶段性进度与决策记录，保留作追溯参考，不再作为当前实现依据：

| 文档 | 内容 |
|---|---|
| [archive/06-待办清单.md](archive/06-待办清单.md) | 历史待办、验收结论与缺口字典 |
| [archive/07-剩余路线图.md](archive/07-剩余路线图.md) | R1~R6 分轮路线图、每轮验收断言与构建纪律 |
| [archive/08-形态决策.md](archive/08-形态决策.md) | 形态决策过程与 M2 执行记录、回退路径 |

## 相关组件文档

- [../kernel/patches/README.md](../kernel/patches/README.md)：补丁队列与逐条验证状态
- [../kernel/aurora/fingerprint/README.md](../kernel/aurora/fingerprint/README.md)：指纹运行时核心
- [../console/README.md](../console/README.md)：早期 Compose 控制端
- [../tools/README.md](../tools/README.md)：校验与回归工具
- [../tools/regression/README.md](../tools/regression/README.md)：实机回归页
- [../release/README.md](../release/README.md)：签名与发布流程
- [../THIRD_PARTY.md](../THIRD_PARTY.md)：上游来源与许可
