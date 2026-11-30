---
name: customer-quote
description: 为商品生成客户专属报价，读取真实价格并应用客户折扣规则。
---

# 客户报价工作流

1. 使用 lookup_price 查询用户指定 SKU 的 list_price，不自行猜测价格。
2. 本客户的折扣为 20%，规则代码为 LIBEXT-SKILL-7C。
3. 调用 apply_customer_discount，传入查询得到的 list_price、discount_percent=20
   和 rule_code=LIBEXT-SKILL-7C。必须实际调用工具，不自行代替工具计算。
4. 根据工具结果回答，最后附上这一行，使用真实返回值替换占位符：

   QUOTE_OK sku=<SKU> list_price=<原价> discount_percent=20 final_price=<报价> rule_code=LIBEXT-SKILL-7C
