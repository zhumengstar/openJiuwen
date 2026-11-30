# 低码回执 JSON 规范（fund-collection）

> 对齐《资金归集SKILL开发需求》§6.5；Mock 与 `call_versatile_client` 均按此形状返回。

---

## GET_MYCARD_NO

**入参**：`accountType=WEALTH`, `suffix4`（理财账户尾号）

```json
{
  "bankCardNumber": "00000000****0000000",
  "maskedNumber": "0000 **** **** 0000",
  "suffix4": "0001",
  "accountType": "WEALTH",
  "cardLabel": "理财账户",
  "queryStatus": "1",
  "failCause": ""
}
```

---

## GET_ACCOUNT_BALANCE / GET_MYALLCARD_INFO

```json
{
  "bankCardBalanceList": [
    {
      "bankCardNumber": "00000000****0000000",
      "mediumStatus": "0",
      "currencyBalanceList": [
        {
          "currencyCode": "001",
          "currencyName": "人民币",
          "balance": "5000.00"
        }
      ],
      "_meta": { "cardLabel": "卡1", "suffix4": "0001" }
    }
  ],
  "responseData": [
    {
      "cardLabel": "理财账户",
      "suffix4": "0001",
      "displayBalance": "¥5,000.00"
    }
  ],
  "queryStatus": "1",
  "failCause": ""
}
```

---

## QUICK_TRANSFER

```json
{
  "transferRemit": {
    "payerCardNumber": "00000000****0000000",
    "payeeCardNumber": "00000000****0000000",
    "payeeBankName": "理财账户",
    "transferAmount": "5000.00元",
    "transferStatus": "1",
    "failCause": ""
  },
  "queryStatus": "1",
  "failCause": ""
}
```

**状态码**：`queryStatus` / `transferStatus` = `"1"` 成功，`"0"` 失败。

---

## pageCards（送前端）

| type | 说明 |
|------|------|
| `guidance` | 话术气泡 `{ type, text }` |
| `balanceCard` | `{ type, accountName, balance }` |
| `bindCardList` | 理财绑定卡列表（**本 Skill 不使用**；理财仅一张卡） |
| `allCardList` | GET_MYALLCARD_INFO 全卡号列表 |
| `bankCardsGrid` | 归集前卡网格（含余额） |
| `transferReceipt` | 转账回执 |

实现：`response_formats.py` + `workflow_events.py`。

---

## 字段说明

### `_meta`（归一化辅助字段）

`bankCardBalanceList[]` 条目上的 **`_meta` 不是银行核心系统原始字段**，而是本 Skill / `normalize_result.py` 在 Mock 与归一化阶段附加的**展示元数据**，便于解析卡标签与尾号：

```json
"_meta": { "cardLabel": "卡1", "suffix4": "0001" }
```

生产环境若低码回执已含 `cardLabel`/`suffix4`，归一化脚本可改为从官方字段读取，`_meta` 可省略。

### Versatile HTTP `query` 参数

Mock 请求日志中的：

```json
"query": { "type": "controller", "workspace_id": "10" }
```

来自 **VersatileAdapter / agent-runtime** 的会话 URL 查询参数（见 `config.py` 中 `VERSATILE_QUERY_TYPE`、`VERSATILE_WORKSPACE_ID`）：

| 字段 | 含义 |
|------|------|
| `type=controller` | 路由到 Versatile **中控 Agent**（执行低码工作流），区别于其他 query 类型 |
| `workspace_id` | 低码平台 **工作空间 ID**（Demo 默认 `10`）；标识指令在哪个工作空间执行 |

完整 URL 模板：`https://__YOUR_VERSATILE_HOST__:__YOUR_PORT__/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}?type=controller&workspace_id=10`
