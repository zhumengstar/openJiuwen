---
name: fund_planning_skill
description: 核实理财卡及默认卡可用余额，必要时经确认转账，并购买用户已选产品
---

# 资金筹划与购买

依据已校验的选品及余额摘要办理，不从用户话术推测完整卡号、产品或金额。
每次仅调用一个工具并等待结果；金额按十进制处理，不能自动把缺失余额当零。

1. call_versatile(operation="wealth_balance", arguments={"card_tail":"理财卡末四位"})。
2. 如果可用余额足够，跳到购买。否则调用 call_versatile(operation="default_balance", arguments={})。
3. 两张卡必须不同，合计资金足够。缺口为购买金额减理财卡可用余额。
   若同卡、资金不足或结果不唯一，不继续交易，用 ask_user 询问重选或取消。
4. 缺口转账参数为 {"from_tail":"默认卡末四位","to_tail":"理财卡末四位","amount":"精确缺口"}。
   先 confirm_action(operation="transfer", arguments=上述参数)，用户批准后以完全相同参数调用 call_versatile。
5. 转账成功后重新查询理财卡；仍不足时重查默认卡，按新缺口再次确认。
   不凭转账申请金额推算可用余额；部分到账不得视为已补足。
6. 购买参数为 {"product_id":"已选产品ID","product_name":"已选产品名称","amount":"已选金额"}。
   先 confirm_action(operation="purchase", arguments=上述参数)，批准后以完全相同参数调用 call_versatile。
7. 购买成功以真实业务回执为准。失败或缺少回执时，不重试可能已经发生的交易。

普通 ask_user 不授予交易权限；金额、推荐、选择或业务结果变化后必须重新确认。
查询结果必须明确为人民币可用余额，缺失、重复或失败响应不能用于推算可用资金。
用户说“已完成”不能替代交易回执，不伪造交易流水号，不宣称下游回传了实际未返回的字段。
