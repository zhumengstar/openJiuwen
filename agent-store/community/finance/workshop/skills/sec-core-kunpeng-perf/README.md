# 证券核心场景鲲鹏950性能测试与调优 Skill 组合包

> 本文件是 Skill 组合包（含多个子 Skill）根目录的标准 README。

| 中文名称 | 证券核心场景鲲鹏950性能测试与调优 Skill 组合包 |
| ---- | ------------------- |
| 英文名称 | sec-core-kunpeng-perf |

覆盖证券核心业务系统（集中交易、极速/快速交易柜台、行情、实时风控、清算等）迁移至鲲鹏 950 算力底座及应用过程中的性能测试与调优工作流，按「方案设计 → 执行与监控 → 诊断调优」组织为 3 个子 Skill。

> 说明：本方案不包含任何架构图。架构图属于客户资产，需客户在项目内单独提供或绘制；本 Skill 仅沉淀性能工程方法论与可执行清单。

## 基本功能

- 依据证券核心场景特征制定性能测试目标、负载模型与验收指标
- 支撑基准、对比、时延、吞吐、容量、长稳等测试执行与指标采集
- 提供面向鲲鹏 950 的分层性能诊断与调优方法论与可执行清单
- 子 Skill 分工见下表

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | 「未挂场景」：证券核心鲲鹏性能工程（可后续挂接 `scenario/` 证券交易类场景） |
| 典型流程 | 明确目标 SLA → `perf-test-plan` 产出方案 → `perf-test-exec` 压测采集 → `perf-tuning` 诊断调优 → 回归验证与验收报告 |
| 目标用户 | 券商技术团队、性能测试工程师、基础架构/运维、信创迁移实施人员 |

## 子 Skill 清单

| 子目录 | 英文名称 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|----------|------|------------|
| `perf-test-plan/` | perf-test-plan | 性能测试方案设计 | 产出测试目标、指标、场景、负载模型与工具选型 | 是 |
| `perf-test-exec/` | perf-test-exec | 性能测试执行与监控 | 环境基线、压测执行、监控采集、结果比对 | 是 |
| `perf-tuning/` | perf-tuning | 性能诊断与调优 | 瓶颈定位与编译器/OS/内存/网络/存储/数据库分层调优 | 是 |

每个子目录必须包含符合标准的 `SKILL.md`。

## 目录约定

```
sec-core-kunpeng-perf/
├── README.md
├── perf-test-plan/
│   ├── SKILL.md
│   └── references/
│       └── metrics-baseline-template.md
├── perf-test-exec/
│   ├── SKILL.md
│   └── references/
│       └── monitoring-checklist.md
└── perf-tuning/
    ├── SKILL.md
    └── references/
        └── tuning-parameters-template.md
```

> 本组合包为知识/方法论型 Skill，不附带可执行脚本；如需工程化，可在各子目录新增 `scripts/`、`assets/`。各子 Skill 的 `references/` 提供可填充模板。