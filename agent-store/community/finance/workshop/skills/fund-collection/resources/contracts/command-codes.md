# 指令码（Versatile）

本 Skill 通过 **Versatile HTTP** 调用低码账户/转账工作流。生产宿主使用内部 Java `VersatileClient`（内部组件路径不入库），本仓库 Python Mock 仅用于自测。

## 生产调用（Java）

生产宿主使用内部 Java `VersatileClient`（或宿主等价 HTTP）执行 Versatile 指令；内部组件路径与类名不入库，对接细节以宿主侧内部文档为准。

Python 侧 `scripts/runtime/call_versatile_client.py` **仅 Mock** 同等 HTTP+归一化链路，供 pytest/CLI；**不是**生产权威实现。

## 指令映射表

| Versatile command | 低码 query_intent | 用途 |
|-------------------|-------------------|------|
| `GET_MYCARD_NO` | `Query_Account` | 理财账户 4 位尾号 → 完整卡号 |
| `GET_MYALLCARD_INFO` | `Query_Account` | 名下全部银行卡 |
| `GET_ACCOUNT_BALANCE` | `Query_Account` | 按完整卡号查可用余额 |
| `QUICK_TRANSFER` | `Quick_Transfer` | 卡→理财转账 |

**本 Skill 不使用**：绑定卡列表专用查询、理财申购指令（下游购买 Skill 负责）。

## 归一化脚本（可选）

| 指令码 | query_response_analysis_scripts 示例 |
|--------|--------------------------------------|
| `GET_MYCARD_NO` | `python scripts/normalize_result.py --cmd GET_MYCARD_NO` |
| `GET_MYALLCARD_INFO` | `python scripts/normalize_result.py --cmd GET_MYALLCARD_INFO` |
| `GET_ACCOUNT_BALANCE` | `python scripts/normalize_result.py --cmd GET_ACCOUNT_BALANCE` |
| `QUICK_TRANSFER` | `python scripts/normalize_result.py --cmd QUICK_TRANSFER` |

## 回执通道

| 通道 | 用途 |
|------|------|
| `data` | 决策数据（余额、transferStatus） |
| `pageData` | 前端卡片（balanceCard、bankCardList、transferReceipt） |

## 宿主对接要点

1. 用 Java `VersatileClient`（或等价 HTTP）执行上表指令  
2. 方案生成走确定性逻辑（`scripts/runtime/strategy.py` 或宿主等价实现）  
3. 禁止 LLM 编造余额或执行转账  

详见 [openjiuwen-capabilities.md](openjiuwen-capabilities.md)。
