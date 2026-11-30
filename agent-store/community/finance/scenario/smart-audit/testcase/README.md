# 智能审核 6 Skill 测试用例

`audit-credit-smart-credit-*` 系列 6 个信贷审核 skill 的端到端测试用例与数据生成脚本。

## 目录结构

```
testcase/e2e/
├── verify_all.py                          # E2E：跑 6 skill × 全样本，校验输出结构
├── gen_financial_synthetic.py              # UT：基于脱敏模板生成合成财报样本（示例企业NNN / DEMO000）
├── gen_synthetic.py                       # UT：Faker 生成合成场景样本
└── audit-credit-smart-credit-<skill>/
    └── samples/                           # 18 个样本/ skill
        ├── sample_01.{txt,json}
        └── ...
```

## 6 个 Skill

| skill | 输入 | 输出 |
|---|---|---|
| audit-credit-smart-credit-financial-report | 资产负债表 JSON | 四维度校验报告 |
| audit-credit-smart-credit-report-batch-parsing | 财报文本 | 300-400 字概述 |
| audit-credit-smart-credit-transaction-analysis | 流水文本 | 客户画像+资质评分 |
| audit-credit-smart-credit-transaction-report | 流水文本 | 画像/风险/信审报告 |
| audit-credit-smart-credit-post-loan-inspection | 贷后检查报告 | 14 段字段合并 JSON |
| audit-credit-smart-credit-due-diligence | 客户授信资料 | ~45 段尽调报告 |

## 运行 E2E

前置：已部署 `skills_mcp_server`（端口 8005），配置文本大模型（MiniMax-Text-01）。

```bash
cd testcase/e2e
python verify_all.py
```

输出：`outputs/<skill>/sample_NN.md` + `verify_report.json`（汇总通过率）。
脚本带断点续跑：已有有效输出的样本会跳过。

## 重新生成样本

```bash
# 合成财报样本（示例企业NNN / DEMO000，基于脱敏模板）
python gen_financial_synthetic.py

# 合成场景（需 faker：pip install faker）
python gen_synthetic.py
```

## 校验维度说明

合成数据无标准答案，E2E 仅校验链路/格式/结构完整性，不校验业务准确性：
- `success=True` 且 `result` 非空
- 输出长度合理（单 prompt skill >500 字；多 prompt skill 合并字段 ≥8 键）
- 关键结构标记出现
- JSON 类输出可解析

## 数据来源与合规

- 全部样本均为合成数据方案：财报样本由脱敏模板合成生成器产出，公司名为「示例企业NNN」，证券代码为「DEMO000 / DEMO001」等占位符，不拉取任何真实市场数据
- 合成样本由脚本生成脱敏占位（客户NNN / 示例企业NNN），勿用像真中文姓名
- 已通过 harness-gate-scan PII 扫描，0 敏感信息命中
