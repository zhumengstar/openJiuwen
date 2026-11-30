---
name: contract-read
description: 阅读指定案件的授信合同与平台合作协议关键条款、财务承诺与违约事项，识别已触发或临界的违约风险。用于定向核实合同履行情况与回款归集条款核查。
metadata:
  author: credit-case-agent 维护团队
  version: "1.0.0"
  schema_version: "1.0"
  zh_name: "合同审阅技能"
  category: "信贷调查"
  scenario_refs: "credit-case-agent"
---

# 合同审阅技能

| 中文名称 | 合同审阅技能     |
| ---- | ------------- |
| 英文名称 | contract-read |

审阅本案授信合同与平台合作协议的关键条款、财务承诺与违约事项，识别已触发或临界违约。

## 基本功能

- 关键条款与财务承诺提取
- 承诺履行状态核查
- 违约事项与临界违约识别
- 回款归集条款与实际归集率比对

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 定向核实合同履行情况；平台类客户回款归集条款核查 |
| 不适用 | 非本案合同文本；合同起草或法律意见出具 |
| 目标用户 | 对公信贷调查岗、风险经理（contract-analyst 子代理 持有） |
| 输入 | caseId |
| 输出 | 关键条款清单、归集率比对 等结构化结果 |

## 何时使用

用户提到：合同、协议、条款、财务承诺、违约、归集条款

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `caseId` | 是 | 案件编号 |

## 输出契约

| 输出 | 说明 |
|------|------|
| 关键条款清单 | 承诺内容、当前状态、是否触发违约 |
| 归集率比对 | 合同承诺归集率与实际值 |
| 证据入链 | 返回 evidenceId，source_tool=contract_read |

## 步骤（Agent 执行指引）

1. 确认 caseId 为本案编号
2. 调用 `contract_read(caseId)` 获取条款与承诺清单
3. 逐条比对履行状态，标注已触发/临界违约；引用 evidenceId 支撑结论

## 脚本 / 工具

| 工具 / 脚本 | 用途 |
|------|------|
| `contract_read` | 合同审阅（contract-analyst 子代理 持有，LocalFunction 确定性实现） |
| `scripts/contract_read.py` | 自包含计算核心（仅标准库，可离线 CLI 运行） |

## 可迁移边界

- 可复用：本 `SKILL.md`、`scripts/contract_read.py`、`references/tool-contract.json`、`assets/mock-data.json`（均不依赖本项目代码）
- 需重写：数据切片注入与业务落库适配器（证据、状态、审计属平台能力）
- 迁移步骤：复制本目录 → 按 `references/tool-contract.json` 注册同名工具或调用 `python scripts/contract_read.py` → 由目标平台按 `payload.raw` 契约注入数据
- 边界：脚本不访问数据库/网络，不 import 目标项目业务模块


## 数据与资产

- `assets/mock-data.json`：虚构演示数据（按案件号索引，键 `contracts`）。
- 生产/联调由平台按 `payload.raw` 注入真实数据切片；脚本本身不读取该资产。
- CS-2026-005 为无资料对照案，资产中不提供其数据（工具走 no_data 分支，不伪造）。

## 依赖

- MCP：无
- 其他 Skill：无（归集率可与 cashflow-analysis 结果互证）
- 环境变量：无（模型接入见 `dryrun/backend/.env.example`）

## 目录约定

```
contract-read/
├── SKILL.md
├── scripts/
│   └── contract-read.py
├── references/
│   └── tool-contract.json
└── assets/
    └── mock-data.json
```
