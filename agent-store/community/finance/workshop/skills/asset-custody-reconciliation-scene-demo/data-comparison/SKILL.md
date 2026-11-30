# 数据比对Skill

## 概述

比对托管业务系统数据和确认单数据，自动识别差异并生成差异报告。

## 功能特性

- 读取系统导出数据（Excel/JSON）
- 读取确认单解析结果（JSON）
- 自动比对关键字段
- 生成差异报告
- 支持批量比对
- 支持多种数据格式

## 比对字段

### 必比对字段
- **确认份额** (`confirm_shares`)
- **确认金额** (`confirm_amount`)
- **手续费** (`commission_fee`)

### 可选比对字段
- **净值日期** (`nav_date`)
- **确认日期** (`confirm_date`)
- **基金代码** (`security_code`)

## 前提条件

```bash
pip install pandas openpyxl
```

## 使用方法

### 基本使用

```python
from data_comparison import DataComparator

# 初始化比对器
comparator = DataComparator(
    tolerance_amount=0.01,  # 金额容差
    tolerance_shares=0.01   # 份额容差
)

# 比对两组数据
results = comparator.compare(
    system_data="./入款指令查询结果_20260717.xls",
    confirmation_data="./邮件附件识别结果.json"
)

# 生成报告
comparator.generate_report(results, output_file="./比对结果.json")
```

### 详细比对

```python
# 比对详细数据
detailed_results = comparator.compare_detailed(
    system_records=system_data,
    confirmation_records=confirmation_data,
    match_keys=["基金名称", "基金代码"]
)

# 输出差异明细
for result in detailed_results:
    if not result["matched"]:
        print(f"差异: {result['key']}")
        for diff in result["differences"]:
            print(f"  {diff['field']}: {diff['system']} vs {diff['confirmation']}")
```

## API参考

### DataComparator类

#### 方法

| 方法 | 参数 | 说明 |
|------|------|------|
| `compare(system_data, confirmation_data)` | 数据路径 | 基础比对 |
| `compare_detailed(records1, records2, match_keys)` | 详细参数 | 详细比对 |
| `generate_report(results, output_file)` | 输出文件 | 生成报告 |
| `read_excel(file_path)` | 文件路径 | 读取Excel |
| `read_json(file_path)` | 文件路径 | 读取JSON |

#### 配置项

| 配置 | 默认值 | 说明 |
|------|--------|------|
| `tolerance_amount` | 0.01 | 金额容差 |
| `tolerance_shares` | 0.01 | 份额容差 |
| `tolerance_fee` | 0.01 | 手续费容差 |

## 数据格式

### 系统数据格式（Excel）

| 字段 | 说明 |
|------|------|
| 基金名称 | 基金/产品名称 |
| 基金代码 | 基金代码 |
| 确认份额 | 确认份额数量 |
| 确认金额 | 确认金额 |
| 手续费 | 手续费 |
| 净值日期 | 净值日期 |

### 确认单数据格式（JSON）

```json
{
  "file_name": "xxx_赎回确认书.pdf",
  "doc_type": "赎回确认书",
  "data": {
    "confirm_shares": "50000.00",
    "confirm_amount": "500000.00",
    "commission_fee": "1500.00"
  }
}
```

## 比对结果格式

```json
{
  "total": 10,
  "matched": 8,
  "different": 2,
  "not_found": 0,
  "details": [
    {
      "key": "示例优势增长混合_DEMO000",
      "matched": false,
      "differences": [
        {
          "field": "confirm_amount",
          "system": "500000.00",
          "confirmation": "499500.00",
          "diff": 500.00,
          "diff_percent": 0.1
        }
      ]
    }
  ]
}
```

## 误差说明

### 容差机制

由于计算精度或四舍五入原因，允许一定的误差：

| 字段 | 默认容差 | 说明 |
|------|----------|------|
| 金额 | 0.01元 | 最小货币单位 |
| 份额 | 0.01份 | 最小份额单位 |
| 手续费 | 0.01元 | 最小货币单位 |

### 百分比容差

对于大额交易，可配置百分比容差：

```python
comparator = DataComparator(
    tolerance_percent=0.001  # 0.1%容差
)
```

## 差异分类

| 类型 | 说明 | 处理方式 |
|------|------|----------|
| `exact` | 完全匹配 | 无需处理 |
| `tolerance` | 容差范围内 | 标记为匹配 |
| `difference` | 存在差异 | 需要复核 |
| `not_found` | 未找到匹配 | 需要排查 |

## 错误处理

| 错误码 | 说明 | 处理方式 |
|--------|------|----------|
| C001 | 文件不存在 | 检查路径 |
| C002 | 数据格式错误 | 检查数据格式 |
| C003 | 缺少关键字段 | 添加字段映射 |
| C004 | 比对失败 | 检查数据内容 |

## 示例

详见 `example.py`
