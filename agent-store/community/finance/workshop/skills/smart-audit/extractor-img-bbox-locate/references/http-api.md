# HTTP API 调用示例

## 统一入口 `/skill/call`

### 单字段定位

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "locate-field",
    "params": {
      "field_name": "收款人",
      "field_value": "客户A",
      "images": ["base64_encoded_string"],
      "vl_config": {
        "api_key": "__YOUR_API_KEY__",
        "api_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_MODEL_NAME__"
      }
    }
  }'
```

### 批量定位

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "locate-all-fields",
    "params": {
      "fields": {"收款人": "客户A", "金额": "10000.00"},
      "images": ["base64_page1", "base64_page2"],
      "vl_config": {
        "api_key": "__YOUR_API_KEY__",
        "api_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_MODEL_NAME__"
      }
    }
  }'
```

## 独立端点 `/skill/{skill_name}`

### 单字段定位

```bash
curl -X POST http://localhost:8005/skill/locate-field \
  -H "Content-Type: application/json" \
  -d '{
    "field_name": "收款人",
    "field_value": "客户A",
    "images": ["base64_encoded_string"],
    "vl_config": {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "__YOUR_MODEL_NAME__"}
  }'
```

### 批量定位

```bash
curl -X POST http://localhost:8005/skill/locate-all-fields \
  -H "Content-Type: application/json" \
  -d '{
    "fields": {"收款人": "客户A", "金额": "10000.00"},
    "images": ["base64_encoded_string"],
    "vl_config": {"api_key": "__YOUR_API_KEY__", "api_url": "__YOUR_BASE_URL__", "model": "__YOUR_MODEL_NAME__"}
  }'
```

## 统一响应格式

```json
{
  "success": true,
  "error_code": 0,
  "error_message": null,
  "data": {
    "success": true,
    "bboxes": {
      "收款人": [120, 350, 480, 390],
      "金额": [500, 600, 800, 640]
    },
    "error": null,
    "processing_time_ms": 3200.0
  }
}
```

## 列出已注册 Skill

```bash
curl http://localhost:8005/skill/list
```
