# IntentAgent Builder 0.1.1 Release Notes

| 中文名称 | 意图智能体构建器             |
| ---- | -------------------- |
| 英文名称 | intent-agent-builder |

## 发布定位

`0.1.1` 已通过 CI/CD 门禁，当前等待创建注释发布标签，面向**单标签、闭集 Intent 分类**。
它交付由 Intent Ingestion、Data Factory、Intent Agent Developer、Orchestrator、Evaluation
和 WebUI 组成的构建与验证闭环。

本版本不承诺开放域拒识（OOD / `NO_MATCH`）。该能力及其独立数据、阈值校准和防退化验证
已延期至 `0.1.2`。不要将本版闭集评测结果表述为开放域效果。

## 已交付能力

| 模块 | 用户可见能力 | 入口与说明 |
| --- | --- | --- |
| Intent Ingestion | 验收分层 Intent 清单、检查结构与语义冲突，并支持人工修订后复验 | [使用指南](../../guides/intent-ingestion-usage.md) / [L1](../../architecture/intent-ingestion/L1-architecture.md) |
| Data Factory | 合成与质检样本、去重、工作区产物交付和 A2A 协同 | [使用指南](../../guides/data-factory-usage.md) / [L1](../../architecture/data-factory-agent/L1-architecture.md) |
| Intent Agent Developer | 生成 Router 配置和可独立启动、健康检查、A2A 预测的候选产物 | [使用指南](../../guides/intent-agent-developer-usage.md) / [L1](../../architecture/intent-agent-developer/L1-architecture.md) |
| Orchestrator | 按 Builder Session 与任务状态组织专业 Agent 的 A2A 调用和控制流 | [L1](../../architecture/intent-agent-orchestrator/L1-architecture.md) |
| Evaluation | 用冻结、可执行的验收规则评测候选，输出可审计结论和归因 | [L1](../../architecture/evaluation-agent/L1-architecture.md) |
| WebUI | 创建 Builder Session、提交自然语言任务、管理工作区并展示过程与终态 | [L1](../../architecture/webui/L1-architecture.md) / [L2](../../architecture/webui/L2-architecture.md) |

六个模块的安装方式、进程入口和部署限制见[部署说明](../../deployment/README.md)。

跨 Builder 的公开能力边界见
[Finance Builder Release Notes](../../../../RELEASE_NOTES.md)。

## 发布验收摘要

发布门禁采用冻结规则：`accuracy >= 0.93 AND coverage >= 0.98`。受控发布运行
`504b1fdf` 的结论为 `passed`：coverage `0.9823`（1052/1071），accuracy `0.9468`
（996/1052）。公开仓库只保留本节摘要，不分发受控测试集或逐样本运行快照。

公开仓库不包含受控实验的原始样本、逐样本记录、日志或任何客户/机构专有材料。

## 已知限制

- OOD / `NO_MATCH`、多机 Workspace Service、跨机器会话数据面和知识准备的完整管理能力不在本期范围；
- 评测链路当前不做样本级重试；`0.1.2` 将在引入重试后恢复更严格的 coverage 门禁；
- 容器、多实例、容量、P95 性能及 Linux/macOS 验证不作为本版已验证承诺。

## 安装与验证

```powershell
cd community/finance/workshop/builder
python -m pip install -e ".\base"
python -m pip install -e ".\intent-agent-builder[test,runtime,data-factory,orchestrator,evaluation]"
python -m pytest intent-agent-builder/tests -q
```

## 发布事实

| 项目 | 值 |
| --- | --- |
| 发布标签 | 待创建：`finance-intent-agent-builder-v0.1.1` |
| 发布源 | 待创建标签所指向的最终提交 |
| 包版本 | `openjiuwen-finance-intent-agent-builder==0.1.1` |
| 许可证 | Apache-2.0 |
| 发布决定 | GO，限闭集范围；待创建标签 |

发布前质量、安全、隐私和制品检查记录见 [checklist.md](./checklist.md) 与
[manifest.yml](./manifest.yml)；公开发布报告见 [reports/](./reports/README.md)。
