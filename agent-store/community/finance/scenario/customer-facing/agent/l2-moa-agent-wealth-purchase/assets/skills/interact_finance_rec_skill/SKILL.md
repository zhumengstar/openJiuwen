---
name: interact_finance_rec_skill
description: 根据换一批、风险偏好或期限变化重新筛选理财产品，并核实可办理卡信息
---

# 多轮筛选

1. call_mcp(operation="refine", arguments={"filters":{...}})。只有用户表达的新条件放入 filters；
   空 filters 表示保持条件换一批，值“0”表示重置该筛选项。
2. 等待该操作完成，成功回执的 summary.products 是本轮可选列表。
3. 列表为空时继续收集条件或询问取消，不退回旧列表绕过新筛选；名单非空时进入选品 Skill。

允许筛选字段：filterConsignment、filterLowestBuyAmt、filterRiskLevel、filterProdType、
filterCurrtype、filterStatus、filterOrganization、filterFinanceChoice、filterCurrentProd、filterDayProd、
filter06FixProd、filter612FixProd、filter12FixProd、QueryFundStatus、sortType。
风险等级 filterRiskLevel 为 1–5；多选用竖线，如“1|2”；对应期限开关用“1”。
无法确定枚举含义时使用 ask_user 澄清，不从收益描述编造筛选编码。
不索取鉴权信息，不在筛选条件中加入卡号、会话参数或其他后台字段。
