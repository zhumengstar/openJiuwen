---
name: product_select_skill
description: 根据当前推荐列表接收用户选择，校验产品与金额并记录后续资金筹划所需数据
---

# 选择产品与金额

根据本轮已展示的产品收集选择。用户可以回复编号或名称；编号按展示顺序转换成 product_id，同名需澄清。
未指明产品或金额时使用原生 ask_user，不猜测金额，不把期限、收益率当金额。
不满意时转入交互式筛选，不默认购买任意产品。

调用 call_mcp(operation="select", arguments={"product_id":"产品ID","amount":"50.00"})。
该操作验证产品是否属于当前有效推荐及金额是否合法；未通过时按业务提示纠正，不改用旧名单绕过校验。
成功回执的 summary 包含 product_id、name、amount、card_tail，供后续办理使用。
此步骤只记录选择，不提交购买，不弹出重复交易确认；重推荐后需要重新选择。
接着读取 fund_planning_skill/SKILL.md 核实资金并办理购买。
