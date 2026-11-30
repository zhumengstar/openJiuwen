# 理财购买技能组合包

> 本文件是 **Skill 组合包（含多个子 Skill）** 根目录的 README。
> - 组合包根目录：本 `README.md`（必填）
> - 每个子 Skill：各自目录下的 `SKILL.md`（必填）

| 中文名称 | 理财购买技能组合包 |
| ---- | -------------- |
| 英文名称 | wealth_purchase |

覆盖理财产品从首次推荐、多轮筛选、选品定额到资金核对与购买的完整办理链路，以工具回执为准，禁止凭话术推测卡号、产品与金额。

## 基本功能

- 首次理财推荐：获取推荐产品列表与可办理理财卡末四位
- 多轮筛选：按换一批、风险偏好、期限等条件重新筛选取候选产品
- 选品与定额：接收用户选择，校验产品归属与金额合法性并记录办理数据
- 资金筹划与购买：核对理财卡/默认卡余额、缺口转账二次确认、提交购买
- 全链路风控约束：交易前 confirm_action、金额十进制处理、以真实业务回执为唯一成功依据
- 子 Skill 分工见下表

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | （零售财富的理财购买流程） |
| 典型流程 | 首次推荐（`product_recommend_skill`）→ 多轮筛选（`interact_finance_rec_skill`）→ 选品与定额（`product_select_skill`）→ 资金筹划与购买（`fund_planning_skill`）→ 购买回执交付 |
| 目标用户 | 理财客户（对话式办理），以及智能客服 / 理财助手研发与配置人员 |

## 子 Skill 清单

| 子目录 | 英文名称 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|----------|------|------------|
| `product_recommend_skill/` | product_recommend_skill | 首次推荐技能 | 调用 `recommend` 获取首轮推荐产品与办理卡末四位，产出本轮可选列表 | 是 |
| `interact_finance_rec_skill/` | interact_finance_rec_skill | 多轮筛选技能 | 按新增筛选条件调用 `refine` 换一批或重筛，并核实可办理卡信息 | 是 |
| `product_select_skill/` | product_select_skill | 选品定额技能 | 把编号/名称映射为 `product_id`，调用 `select` 校验产品与金额并记录办理数据 | 否（依赖本轮已展示列表） |
| `fund_planning_skill/` | fund_planning_skill | 资金筹划与购买技能 | 核对理财卡与默认卡余额，缺口转账与购买均先确认后执行，以回执判定结果 | 否（依赖已校验选品） |

每个子目录必须包含符合标准的 `SKILL.md`，并按需附带 `scripts/`。

## 关键约束

- 卡号只使用回执中的末四位，产品与金额只取自已校验的推荐/选择结果，不从聊天文本拼接
- 查询结果必须是明确的人民币可用余额；缺失、重复或失败响应不得用于推算可用资金
- 转账与购买均须先 `confirm_action` 并经用户批准，再以完全相同参数调用 `call_versatile`
- 金额按十进制处理，缺口为购买金额减理财卡可用余额；部分到账不视为已补足
- 购买成功以真实业务回执为准，失败或无回执时不重试可能已发生的交易，不伪造流水号

## 目录约定

```
wealth_purchase/
├── README.md                        # 组合包必填
├── product_recommend_skill/
│   ├── SKILL.md                     # 子 Skill 必填
│   └── scripts/normalize_recommend.py
├── interact_finance_rec_skill/
│   ├── SKILL.md
│   └── scripts/call_mcp.py、normalize_binding.py
├── product_select_skill/
│   ├── SKILL.md
│   └── scripts/validate_selection.py
└── fund_planning_skill/
    ├── SKILL.md
    └── scripts/fund_planning.py
```
