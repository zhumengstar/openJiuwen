# 指令管理 API 使用说明

## 概述

本系统为 AAS 托管账务管理系统提供完整的指令管理功能，支持资金划转指令的全生命周期管理，包括申购、赎回和资金调拨。

## 指令类型

| 类型代码 | 说明 | 描述 |
|---------|------|------|
| subscribe | 申购指令 | 资金划入投资组合 |
| redeem | 赎回指令 | 资金从投资组合划出 |
| transfer | 调拨指令 | 不同账户间的资金调拨 |

## 指令状态

| 状态代码 | 说明 | 描述 |
|---------|------|------|
| pending | 待审核 | 指令已提交，等待审核 |
| approved | 已审核 | 审核通过，等待执行 |
| rejected | 已拒绝 | 审核未通过 |
| executed | 已执行 | 指令已成功执行 |
| cancelled | 已撤销 | 指令被撤销 |

## API 端点

### 1. 获取指令列表

```
GET /api/instructions
```

**查询参数：**
- `portfolio_id` (可选): 投资组合ID
- `type` (可选): 指令类型 (subscribe/redeem/transfer)
- `status` (可选): 指令状态

**示例：**
```bash
# 获取所有指令
curl http://localhost:8000/api/instructions

# 获取待审核指令
curl http://localhost:8000/api/instructions?status=pending

# 获取特定投资组合的申购指令
curl http://localhost:8000/api/instructions?portfolio_id=PF001&type=subscribe
```

**响应示例：**
```json
[
  {
    "id": "INS001",
    "instruction_no": "INS20260717001",
    "portfolio_id": "PF001",
    "type": "subscribe",
    "direction": "in",
    "amount": 5000000.00,
    "account_no": "00000000****0000000",
    "account_name": "示例集团财务有限公司",
    "bank_name": "示例银行示例市分行",
    "status": "pending",
    "submitter": "客户甲",
    "reviewer": null,
    "execute_time": null,
    "remarks": "企业年金季度申购",
    "created_at": "2026-07-17T09:30:00",
    "updated_at": "2026-07-17T09:30:00"
  }
]
```

### 2. 获取我的指令

```
GET /api/instructions/my
```

**查询参数：**
- `username` (可选): 用户名
- `status` (可选): 指令状态

**示例：**
```bash
# 获取 demo_user 的所有指令
curl http://localhost:8000/api/instructions/my?username=demo_user

# 获取 demo_user 的待审核指令
curl http://localhost:8000/api/instructions/my?username=demo_user&status=pending
```

### 3. 获取指令详情

```
GET /api/instructions/{instruction_id}
```

**示例：**
```bash
curl http://localhost:8000/api/instructions/INS001
```

### 4. 创建指令

```
POST /api/instructions
```

**请求体：**
```json
{
  "id": "INS011",
  "instruction_no": "INS20260717011",
  "portfolio_id": "PF001",
  "type": "subscribe",
  "direction": "in",
  "amount": 1000000.00,
  "account_no": "00000000****0000000",
  "account_name": "测试账户",
  "bank_name": "示例银行",
  "status": "pending",
  "submitter": "测试用户",
  "created_at": "2026-07-17T12:00:00",
  "updated_at": "2026-07-17T12:00:00"
}
```

### 5. 更新指令

```
PUT /api/instructions/{instruction_id}
```

### 6. 审核指令（通过）

```
PUT /api/instructions/{instruction_id}/approve?reviewer=审核人
```

**注意：** 只能审核待处理状态的指令

### 7. 拒绝指令

```
PUT /api/instructions/{instruction_id}/reject?reviewer=审核人
```

**注意：** 只能拒绝待处理状态的指令

### 8. 执行指令

```
PUT /api/instructions/{instruction_id}/execute
```

**注意：** 只能执行已审核状态的指令

### 9. 撤销指令

```
PUT /api/instructions/{instruction_id}/cancel
```

**注意：** 只能撤销待审核或已审核状态的指令

### 10. 获取指令统计

```
GET /api/instructions/stats/summary
```

**响应示例：**
```json
{
  "total_count": 10,
  "total_amount": 57500000.00,
  "by_status": {
    "pending": {"count": 3, "total_amount": 24500000.00},
    "approved": {"count": 2, "total_amount": 10000000.00},
    "rejected": {"count": 1, "total_amount": 5000000.00},
    "executed": {"count": 3, "total_amount": 16000000.00},
    "cancelled": {"count": 1, "total_amount": 2000000.00}
  },
  "by_type": {
    "subscribe": {"count": 4, "total_amount": 20500000.00},
    "redeem": {"count": 3, "total_amount": 10000000.00},
    "transfer": {"count": 3, "total_amount": 27000000.00}
  },
  "by_submitter": {
    "客户甲": {"count": 3, "total_amount": 12500000.00},
    "客户乙": {"count": 2, "total_amount": 7000000.00},
    "客户丙": {"count": 2, "total_amount": 13000000.00}
  },
  "generated_at": "2026-07-17T12:00:00"
}
```

## 指令数据示例

系统预置了 10 条模拟指令数据，涵盖：

### 按状态分布：
- 待审核（pending）: 3 条
- 已审核（approved）: 2 条
- 已拒绝（rejected）: 1 条
- 已执行（executed）: 3 条
- 已撤销（cancelled）: 1 条

### 按类型分布：
- 申购（subscribe）: 4 条
- 赎回（redeem）: 3 条
- 调拨（transfer）: 3 条

### 涉及的提交人：
- 客户甲: 3 条指令
- 客户乙: 2 条指令
- 客户丙: 2 条指令
- 客户丁: 1 条指令
- 客户戊: 1 条指令
- 客户己: 1 条指令

## 业务规则

1. **状态流转：** pending → approved/rejected → executed/cancelled
2. **审核规则：** 只有 pending 状态的指令才能被审核或拒绝
3. **执行规则：** 只有 approved 状态的指令才能被执行
4. **撤销规则：** pending 或 approved 状态的指令可以被撤销
5. **编号唯一性：** 指令编号必须唯一，系统会检查重复

## 注意事项

1. 所有 API 响应都遵循 RESTful 规范
2. 使用 JSON 格式进行数据交换
3. 错误的请求会返回适当的 HTTP 状态码和错误信息
4. 所有时间字段使用 ISO 8601 格式
5. 金额字段使用 float 类型，精确到分
