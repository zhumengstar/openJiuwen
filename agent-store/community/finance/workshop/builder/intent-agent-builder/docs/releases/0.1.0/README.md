# IntentAgent Builder 0.1.0 Release Notes

> 状态：版本范围已冻结，正式标签待维护者确认。初始实现已通过 !504 合入
> `openJiuwen/agent-store:finance`；版本号修正 !526 已合入，归档 PR !533 的前置依赖已满足。

发布检查见 [0.1.0 发布自检清单](./checklist.md)。发布事实见
[manifest.yml](./manifest.yml)，实际执行结果见
[0.1.0 发布验证报告](./reports/release-validation.md)。

## 1. 本次交付

`0.1.0` 测试版本交付三个可独立使用的 Agent。

| 模块 | 主要交付 |
| --- | --- |
| Intent Ingestion Agent | 验收已分层 Intent 清单，检查 Layer 结构与语义冲突，支持人工判断、修订复验、结果持久化和 Runtime 调用 |
| Data Factory Agent | 数据合成、数据质检、样本去重、数据集划分，以及基于 openJiuwen Workflow 的任务编排和 A2A 接入 |
| Intent Agent Developer | Router SPI、Vector Similarity Router、配置生成、Intent Agent 代码产物生成和基于评测归因的配置调整 |

Intent Agent Orchestrator 和 Evaluation Agent 未在本测试版本实现，不属于
`0.1.0` 可用能力。

架构入口见 [0.1.0 架构快照](./architecture-snapshot.md)。

## 2. 兼容性与安装

| 项目 | 版本 |
| --- | --- |
| IntentAgent Builder | `0.1.0` |
| Intent Ingestion Agent | `0.1.0` |
| Data Factory Agent | `0.1.0` |
| Intent Agent Developer | `0.1.0` |
| Python 分发包 | `0.1.0` |
| Python | `>=3.11.4,<3.14` |
| openJiuwen | `0.1.16` |
| openJiuwen Runtime Service | `0.1.0` |

```powershell
python -m pip install -e ".[test,runtime,data-factory]"
```

## 3. 验证状态

| 模块 | 已记录证据 | 当前结论 |
| --- | --- | --- |
| Intent Ingestion Agent | [测试验收报告](./reports/intent-ingestion-acceptance.md) | 工程验收通过，存在已知限制 |
| Data Factory Agent | [测试验收报告](./reports/data-factory-acceptance.md) | 本地主要能力通过，远程模型测试存在未执行项 |
| Intent Agent Developer | [使用指南：验证结果](../../guides/intent-agent-developer-usage.md#9-验证结果) | 模块测试、产物构建和隔离安装通过 |
| 发布 E2E 与非远程回归 | [发布验证报告](./reports/release-validation.md) | `328 passed, 1 skipped, 17 deselected` |
| 迁仓及版本修正最终复验 | [发布验证报告：补充复验](./reports/release-validation.md#8-迁仓及版本修正补充复验) | `337 passed, 15 skipped` |

Data Factory 的真实远程服务、性能和生产部署执行状态，以其测试验收报告记录为准。

## 4. 已知限制

- 当前没有统一的 Intent Agent Orchestrator，三个模块需要分别调用；
- Evaluation Agent 尚未实现；
- 只验证了本地文件持久化，没有验证共享存储和多实例并发；
- 没有完成 Docker、Kubernetes、容量和 P95 延迟验收；
- 部分模型或 Knowledge Service 测试使用确定性替身；
- Data Factory 远程模型与 embedding 测试需要外部凭据，未执行项不能视为通过；
- Linux 和 macOS 尚未形成统一验证结论。

## 5. 发布谱系

| 事项 | 状态 | 锚点 |
| --- | --- | --- |
| 初始实现进入正式 `finance` | 已完成 | !504，合入提交 `03db0ba33cda70ac5b37377db4debe0fe5231173` |
| 发布版本统一为 `0.1.0` | 已完成 | !526，合入提交 `a9a8368b2df2be714d5ffc40264d361c7ec2ebbc` |
| 发布资料归档 | 待合入 | !533，前置依赖 !526 已满足 |
| 发布标签 | 待维护者确认 | 计划名称 `finance-intent-agent-builder-v0.1.0` |

完整机器可读信息见 [manifest.yml](./manifest.yml)。创建标签后应同时回填标签状态。

## 6. 发布前未完成项

- [x] 初始实现已通过 !504 进入 `openJiuwen/agent-store:finance`
- [x] 版本号修正 !526 已进入 `openJiuwen/agent-store:finance`
- [x] Data Factory 使用指南和测试验收报告已完成
- [x] Intent Agent Developer 使用指南已整理到 `docs/guides/`
- [x] 候选分支已完成三模块端到端和全仓非远程回归
- [x] 迁仓和版本修正分支已重新执行完整测试
- [x] 发布自检清单已填写
- [ ] 发布风险已由维护者确认
- [ ] 最终合入提交和 `0.1.0` 标签已记录
