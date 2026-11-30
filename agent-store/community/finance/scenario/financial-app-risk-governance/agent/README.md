# 金融AI应用风险治理智能体

| 中文名称 | 金融AI应用风险治理智能体                    |
| ---- | -------------------------------------- |
| 英文名称 | financial-app-risk-governance-agent    |

本 Agent 编排 app-risk-suite 技能组合包与 app-risk-classifier 工具，提供端到端的 AI 应用风险分类分级治理能力。

## 基本功能

- 五维风险评估对话编排：用户输入应用描述 → 推荐五维等级 → 风险定级 → 管控查询
- 批量盘点工作流：导入应用清单 → 批量分级 → 热力可视化 → 差异分析 → 报表导出
- 案例对标：检索 22 条行业典型案例，辅助人工定级决策

## 业务场景

| 维度     | 说明                                       |
| -------- | ------------------------------------------ |
| 角色定位 | 银行保险 AI 应用风险分类分级治理入口        |
| 触发方式 | DryRun Web UI / CLI 脚本                   |
| 输入     | 应用名称、五维等级、批量 CSV/Excel 文件     |
| 输出     | 风险等级、判定过程、监管报表 Excel          |

## 本工程职责与 workshop 引用

| 部分             | 路径                                           | 说明                          |
| ---------------- | ---------------------------------------------- | ----------------------------- |
| 智能体实现       | `dryrun/`                                      | Flask 后端 + 前端 UI          |
| workshop 精品真源 | `workshop/skills/app-risk-suite/`             | 8 个子 Skill 实现             |
| workshop 精品真源 | `workshop/tools/app-risk-classifier/`         | Flask 规则引擎 + Excel 生成器  |
| 本目录引用声明   | `skills/app-risk-suite.ref.yaml` 等           | 指向 workshop 资产            |

## 目录结构

```
agent/
├── README.md
└── metadata.json
```

## 快速开始

```bash
cd community/finance/scenario/financial-app-risk-governance/dryrun
pip install -r requirements.txt
python run.py
# 访问 http://127.0.0.1:5000
```

## 配置与安全

- 所有配置通过 YAML 文件驱动（`config/` 目录），无硬编码业务规则
- 自定义应用数据持久化到 `data/custom_apps.json`
- 禁止提交 API Key
