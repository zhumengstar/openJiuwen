# wealthpilot — 财富客户经理助手 Skill 组合包

> 本文件是 **Skill 组合包（含多个子 Skill）** 根目录的 README。
> - 组合包根目录：本 `README.md`（必填）
> - 每个子 Skill：各自目录下的 `SKILL.md`（必填）

| 中文名称 | 财富客户经理助手 Skill 组合包 |
| ---- | ------------------- |
| 英文名称 | wealthpilot  |

覆盖银行零售财富管理场景的客户速览、客户画像、产品深度分析、产品横向对比、推荐理由与推荐话术全流程。基于 wealth-mcp 数据面工具（客户/产品）产出，供 WealthPilot Java 智能体运行时加载。

## 基本功能

- 生成客户初印象速览（200 字内段落式）
- 生成客户 KYC 画像与经营建议
- 单产品深度分析与适用人群判断
- 多产品横向对比矩阵与选择建议
- 将产品匹配结果转化为结构化推荐理由
- 生成电话/微信/面谈等多场景合规推荐话术
- 子 Skill 分工见下表

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/wealthpilot/`](../../../scenario/wealthpilot/) |
| 典型流程 | 客户初印象 / 画像（`wealth-customer-first-impression` / `wealth-kyc-profiling`）→ 产品分析 / 对比（`wealth-product-analysis` / `wealth-product-comparison`）→ 推荐理由（`wealth-recommendation-reason`）→ 推荐话术（`wealth-recommendation-script`） |
| 目标用户 | 银行零售条线客户经理 |

## 子 Skill 清单

| 子目录 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|------|------------|
| `wealth-customer-first-impression/` | 客户初印象 | 生成 200 字内客户初印象总结（画像/财务/风险/需求/服务重点） | 是 |
| `wealth-kyc-profiling/` | 客户画像分析 | 基于客户数据生成 KYC 画像与经营建议 | 是 |
| `wealth-product-analysis/` | 产品深度分析 | 单产品特征、风险收益结构、适用人群解读 | 是 |
| `wealth-product-comparison/` | 产品横向对比 | 2-4 个产品的对比矩阵与选择建议 | 是 |
| `wealth-recommendation-reason/` | 产品推荐理由生成 | 将匹配结果转化为 3-5 条结构化推荐论据 | 是 |
| `wealth-recommendation-script/` | 产品推荐话术生成 | 生成合规的个性化沟通话术（电话/微信/面谈） | 是 |

每个子目录必须包含符合标准的 `SKILL.md`。

## 目录约定

```
wealthpilot/
├── README.md
├── wealth-customer-first-impression/
│   └── SKILL.md
├── wealth-kyc-profiling/
│   └── SKILL.md
├── wealth-product-analysis/
│   └── SKILL.md
├── wealth-product-comparison/
│   └── SKILL.md
├── wealth-recommendation-reason/
│   └── SKILL.md
└── wealth-recommendation-script/
    └── SKILL.md
```
