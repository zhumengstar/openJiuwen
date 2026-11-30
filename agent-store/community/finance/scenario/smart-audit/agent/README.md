# 智能审核智能体

| 中文名称 | 智能审核智能体           |
| ---- | --------------------- |
| 英文名称 | smart-audit-agent |

银行智能信贷审核相关 Agent 实现集合：信贷规则审核、录审一体化（录审 Agent）等 Agent 定义，以及指向 workshop 精品 Skill 的引用编排。

## 基本功能

- 信贷规则审核 Agent（`smart-credit-audit-rule-agent/`）：基于规则配置的申请材料审核
- 录审一体化 Agent（`smart-credit-audit-integration-of-recording-and-review-agent/`）：录入与审核一体流程
- 通过 `../skills/*.ref.yaml` 引用 workshop 中 11 个审核/验证 Skill（审核 5 + 提取 6）
- 与 DryRun 中 `smart-credit-audit-demo` 工作台联调

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 银行信审：材料抽取 → 规则/模型审核 → 标注飞轮 |
| 触发方式 | 工作台 / Agent 编排 |
| 输入 | 信贷申请材料、影像、规则配置 |
| 输出 | 审核结论、抽取字段、合规分析结果 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `smart-credit-audit-rule-agent/`、`smart-credit-audit-integration-of-recording-and-review-agent/` | Agent 定义（README + JSONL 配置） |
| workshop 精品真源 | `community/finance/workshop/skills/smart-audit/` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | `../skills/*.ref.yaml` | 指向 workshop 11 个审核/验证 Skill |
| 验收 | 各 Skill 与 `../dryrun/` 子工程测试 | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── smart-credit-audit-rule-agent/
│   ├── README.md
│   └── smart-credit-audit-rule-agent.jsonl
└── smart-credit-audit-integration-of-recording-and-review-agent/
    ├── README.md
    └── smart-credit-audit-integration-of-recording-and-review-agent.jsonl
```

## 快速开始

优先阅读场景根 [`../README.md`](../README.md) 与 [`../dryrun/README.md`](../dryrun/README.md)，再进入具体子 Agent 目录按其说明启动。

## Workshop 引用

| 角色 | 位置 |
|------|------|
| 唯一精品源 | `community/finance/workshop/skills/smart-audit/` |
| 本 Agent 声明 | `../skills/*.ref.yaml`（11 个引用） |

## 配置与安全

- 禁止提交 API Key；模型与上游服务地址在运行环境配置
- Agent 编排逻辑内嵌于 `../dryrun/` 工作台后端，敏感 prompt 不硬编码入库（按项目脱敏规范）
