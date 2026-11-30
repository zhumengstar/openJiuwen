# CLI 完整文档

## 列出支持的凭证类型

```bash
credential-extractor list-types
```

## 提取凭证信息

```bash
credential-extractor extract \
  --type 信用证 \
  --images /path/to/lc.jpg,/path/to/lc2.png \
  --vl-api-key __YOUR_API_KEY__ \
  --vl-url __YOUR_BASE_URL__ \
  --vl-model __YOUR_MODEL_NAME__
```

### 使用自定义 Prompt

```bash
credential-extractor extract \
  --type 信用证 \
  --images /path/to/lc.jpg \
  --vl-api-key __YOUR_API_KEY__ \
  --vl-url __YOUR_BASE_URL__ \
  --vl-model __YOUR_MODEL_NAME__ \
  --custom-prompt "请从图像中提取以下字段：信用证号、金额、申请人..."
```

### Base64 文件

```bash
credential-extractor extract --type 信用证 --images image.b64 ...
```

### 直接传入 Base64 字符串

```bash
credential-extractor extract --type 信用证 --images iVBORw0KGgoAAAANSUhEUgAA... ...
```

### 将图片转换为 Base64

```bash
credential-extractor to-base64 image.jpg
```

## 错误码

| 错误码 | 含义 |
|--------|------|
| 1001 | 参数校验失败 |
| 1002 | Base64 解码失败 |
| 1003 | 配置加载失败 |
| 1004 | Skill 调用失败 |
| 1005 | VL 模型调用失败 |
| 1006 | VL 模型响应异常 |
