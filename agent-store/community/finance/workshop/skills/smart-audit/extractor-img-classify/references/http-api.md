# HTTP API 调用示例

## 统一入口 `/skill/call`

### 单张图片

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "classification",
    "params": {
      "images": ["/path/to/project/voucher.jpg"],
      "vl_config": {
        "api_key": "__YOUR_API_KEY__",
        "api_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_MODEL_NAME__"
      }
    }
  }'
```

### 多页凭证（整体分析，返回单一结果）

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "classification",
    "params": {
      "images": ["/path/to/project/voucher_page1.jpg", "/path/to/project/voucher_page2.jpg"],
      "vl_config": {
        "api_key": "__YOUR_API_KEY__",
        "api_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_MODEL_NAME__"
      }
    }
  }'
```

### Base64 编码

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "classification",
    "params": {
      "images": ["iVBORw0KGgoAAAANSUhEUgAA..."],
      "vl_config": {
        "api_key": "__YOUR_API_KEY__",
        "api_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_MODEL_NAME__"
      }
    }
  }'
```

## 响应示例

### 在预定义列表中

```json
{
  "success": true,
  "error_code": 0,
  "error_message": null,
  "data": {
    "voucher_type": "电汇凭证",
    "confidence": 0.95,
    "is_in_list": true
  }
}
```

### 不在预定义列表中

```json
{
  "success": true,
  "error_code": 0,
  "error_message": null,
  "data": {
    "voucher_type": "超市小票",
    "confidence": 0.80,
    "is_in_list": false
  }
}
```

### 多页凭证

```json
{
  "success": true,
  "error_code": 0,
  "error_message": null,
  "data": {
    "voucher_type": "信用证",
    "confidence": 0.92,
    "page_count": 3
  }
}
```
