---
name: product_recommend_skill
description: 获取首次理财推荐产品及可办理的理财卡，供后续交互和选品使用
---

# 首次推荐

调用 call_versatile(operation="recommend", arguments={})。
成功回执的 summary.products 是可选产品，summary.card_tail 是办理卡末四位。
不从聊天文本拼接产品，不推测完整卡号；没有真实推荐结果时不继续选品或购买。
产品列表展示后，通过原生 ask_user 询问产品和金额，或是否调整条件。
普通用户输入不代表购买授权。空列表时应调整条件或询问取消，不能宣称购买成功。
