# 企业贷后风险评估智能体

> 本文档是 **Agent（智能体实现）** 资产的标准 README。

| 中文名称 | 企业贷后风险评估智能体               |
| ---- | ------------------------- |
| 英文名称 | post-loan-risk-eval-agent |

企业贷后风险评估智能体：通过外部/行内 MCP 采集数据，经三层递进算法（一票否决 + 多维打分 + 专家规则）评估企业未来 3 个月违约风险，并输出五级分类与评估报告。

## 基本功能

- 三层递进风控算法：Layer1 一票否决（硬止损）→ Layer2 多维加权打分 → Layer3 专家规则修正
- MCP 数据采集适配：外部数据 + 行内数据合并，未配置真实接口时回退内置基线
- 强可解释报告：每个细项给出当前值 / 判断标准 / 得分
- 监管五级分类映射：正常 / 关注 / 次级 / 可疑 / 损失
- 配置驱动：阈值、权重、规则全部集中在 `config/*.yaml`

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 贷后风险管理、风控分析岗的评估引擎 |
| 触发方式 | Python API 调用（`RiskEngine().evaluate`）/ CLI / 上层 Agent 编排 |
| 输入 | 企业元信息 + MCP 采集的外部与行内数据（或 `dataset/` 中脱敏 JSON） |
| 输出 | 结构化评估结果（最终分/五级分类/违约风险）+ Markdown 评估报告 |


## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | 本目录源码 | 对话编排 / 规则 / 服务入口 |
| workshop 精品真源 | `community/finance/workshop/…` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | `../skills|mcp|tools/*.ref.yaml`（如有） | 指向 workshop 资产 |
| 验收 | `testcase/` 或本目录测试 | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── metadata.json            # Agent 元数据（schema_version/id/version/author/licence/tags）
├── core/
│   ├── engine.py            # 核心评估引擎（三层算法 + 报告生成）
│   └── data_merger.py       # 外部 + 行内数据合并器
├── config/
│   ├── scoring.yaml         # Layer2 五维打分阈值与权重
│   └── rules.yaml           # Layer1 否决规则 + Layer3 专家规则
├── data/
│   └── field_dictionary.json # 字段字典（英文键 <-> 中文名 <-> 模块 <-> 来源）
└── mcp/
    ├── external_data_mcp.py # 外部数据 MCP（可接权威/商业数据源，未配置时回退基线）
    └── internal_data_mcp.py # 行内数据 MCP（对接行内接口）
```

## 快速开始

```bash
# 依赖安装
pip install -r ../requirements.txt

# 单个样例评估
python core/engine.py ../dataset/demo_doubtful.json

# 批量样例评估（推荐，见 dryrun/）
python ../dryrun/run_demo.py
```

## 调用示例

```python
import sys
sys.path.append("agent")  # 使 core / mcp 可导入

from core.engine import RiskEngine

engine = RiskEngine()
result = engine.evaluate(company_data)  # company_data 为合并后的统一数据对象
print(result["final_score"], result["classification"])
print(result["report"])                 # Markdown 评估报告
```

## 配置与安全

- 禁止提交 API Key；敏感配置仅通过 `.env`（参考根目录 `.env.example`）注入
- 所有阈值与规则集中在 `config/*.yaml`，不在代码中硬编码
- `data/` 中仅保留字段字典，不含任何真实客户数据
- 企业名称 / 标识符在对外展示时须脱敏

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景说明 | [`../README.md`](../README.md) |
| 脱敏样例 | [`../dataset/`](../dataset/) |
| 可运行样板 | [`../dryrun/`](../dryrun/) |
| Skill 引用 | [`../skills/post-loan-risk-eval-agent.ref.yaml`](../skills/post-loan-risk-eval-agent.ref.yaml) |

## 开源协议

本项目采用 [Apache License 2.0](../LICENSE)。
Copyright 2026 post-loan-risk-eval-agent contributors
