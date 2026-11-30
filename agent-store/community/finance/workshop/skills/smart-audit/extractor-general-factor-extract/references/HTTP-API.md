# 凭证信息提取器 HTTP API 调用说明

通过 Skills MCP Server 的 HTTP API 调用 `credential-extractor` skill。

## 服务启动

```bash
# 在 skills 目录下启动服务
cd __YOUR_SKILLS_DIR__
python -m skills_mcp_server --mode http --port 8005
```

## API 端点

| 端点 | 方法 | 说明 |
|------|------|------|
| `/skill/call` | POST | 统一 Skill 调用入口 |
| `/skill/credential-extractor` | POST | 专用端点（直接调用） |
| `/skill/sync-prompt` | POST | 同步 Prompt 配置（新增/更新） |
| `/skill/query-prompt` | POST | 查询 Prompt 配置 |
| `/skill/activate-prompt` | POST | 激活指定版本的 Prompt |
| `/skill/list` | GET | 列出所有可用 Skills |
| `/skill/reload` | POST | 重新加载 Skills |

## 调用示例

### 1. 列出支持的凭证类型

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{"skill_name": "list-credential-types", "params": {}}'
```

**响应：**

```json
{
  "success": true,
  "error_code": 0,
  "error_message": null,
  "data": {
    "types": ["信用证"],
    "count": 1
  }
}
```

### 2. 提取信用证信息（两阶段流程）

信用证采用专用 Skill 处理，使用两阶段流程：
- **阶段1**：VL 模型将每张图片转换为 HTML
- **阶段2**：LLM 模型从合并的 HTML 中提取结构化数据

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "credential-extractor",
    "params": {
      "credential_type": "信用证",
      "images": ["iVBORw0KGgoAAAANSUhEUgAAA...(完整的Base64编码)..."],
      "vl_config": {
        "api_key": "__YOUR_VL_API_KEY__",
        "api_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_VL_MODEL_NAME__"
      },
      "llm_config": {
        "api_key": "__YOUR_LLM_API_KEY__",
        "api_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_MODEL_NAME__",
        "max_tokens": 4096
      }
    }
  }'
```

**参数说明：**

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| credential_type | string | 是 | 固定为 "信用证" |
| images | List[str] | 是 | 图片 Base64 编码列表（支持多页） |
| vl_config.api_key | string | 是 | VL 模型 API 密钥（图片转HTML） |
| vl_config.api_url | string | 是 | VL API 端点 URL |
| vl_config.model | string | 是 | VL 模型名称 |
| llm_config.api_key | string | 是 | LLM 模型 API 密钥（结构化提取） |
| llm_config.api_url | string | 是 | LLM API 端点 URL |
| llm_config.model | string | 是 | LLM 模型名称 |
| llm_config.max_tokens | int | 否 | 最大输出 token 数（默认 4096） |

**注意**：`llm_config` 是可选参数，如果不提供，系统将使用 `vl_config` 作为 LLM 配置。

**响应（成功）：**

```json
{
  "success": true,
  "error_code": 0,
  "error_message": null,
  "data": {
    "success": true,
    "data": {
      "B2-Receiver's BIC Code": "XXXXCNBJXXX",
      "40A-Form of Documentary Credit": "IRREVOCABLE",
      "31D-Date and Place of Expiry": {
        "Date Of Expiry": "2024-12-31",
        "Place Of Expiry": "CHINA"
      },
      "50-Applicant": "示例进口公司\n示例市示例区...",
      "59-Beneficiary": "示例出口公司\n新加坡...",
      "32B-Currency Code, Amount": {
        "Currency Code": "USD",
        "Amount": "100000.00"
      },
      "43P-Partial Shipments": "ALLOWED",
      "43T-Transhipment": "NOT ALLOWED"
    },
    "html_contents": [
      "<h1>信用证申请书</h1><table>...</table>",
      "<h1>信用证申请书(续)</h1>..."
    ],
    "matched_status": {
      "credential_type": "信用证",
      "matched_skill": true,
      "matched_prompt": false
    }
  }
}
```

### 3. 提取信用证信息（多页凭证）

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "credential-extractor",
    "params": {
      "credential_type": "信用证",
      "images": [
        "iVBORw0KGgoAAAANSUhEUgAAA...(第1页Base64)...",
        "iVBORw0KGgoAAAANSUhEUgBBB...(第2页Base64)..."
      ],
      "vl_config": {
        "api_key": "__YOUR_API_KEY__",
        "api_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_MODEL_NAME__"
      }
    }
  }'
```

### 4. 使用独立端点调用

```bash
curl -X POST http://localhost:8005/skill/credential-extractor \
  -H "Content-Type: application/json" \
  -d '{
    "credential_type": "信用证",
    "images": ["iVBORw0KGgoAAAANSUhEUgAAA..."],
    "vl_config": {
      "api_key": "__YOUR_API_KEY__",
      "api_url": "__YOUR_BASE_URL__",
      "model": "__YOUR_MODEL_NAME__"
    }
  }'
```

## 参数说明

### credential-extractor 参数

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| credential_type | string | 是 | 凭证类型名称（如 "信用证"、"发票"） |
| images | List[str] | 是 | 图片 Base64 编码列表（支持多页） |
| vl_config.api_key | string | 是 | VL 模型 API 密钥 |
| vl_config.api_url | string | 是 | API 端点 URL |
| vl_config.model | string | 是 | 模型名称 |
| vl_config.timeout | int | 否 | 请求超时秒数（默认 60） |

### 响应字段

| 字段 | 类型 | 说明 |
|------|------|------|
| success | bool | 是否成功 |
| error_code | int | 错误码（0 表示成功） |
| error_message | string | 错误描述 |
| data.success | bool | 提取是否成功 |
| data.data | object | 提取的结构化数据 |
| data.matched_status | object | 匹配状态信息 |

### matched_status 字段

| 字段 | 类型 | 说明 |
|------|------|------|
| credential_type | string | 凭证类型 |
| matched_skill | bool | 是否匹配到专用 Skill |
| matched_prompt | bool | 是否匹配到配置 Prompt |

## 错误码

| 错误码 | 含义 |
|--------|------|
| 0 | 成功 |
| 1001 | 参数校验失败 |
| 1002 | Base64 解码失败 |
| 1003 | 配置加载失败 |
| 1004 | Skill 未找到 |
| 1005 | Skill 调用失败 |
| 1006 | VL 模型调用失败 |
| 9999 | 内部错误 |

## 错误响应示例

```json
{
  "success": false,
  "error_code": 1001,
  "error_message": "凭证类型不能为空",
  "data": null
}
```

## 图片 Base64 编码

### 方式一：使用 Python

```python
import base64

# 读取图片并编码
with open("image.jpg", "rb") as f:
    image_base64 = base64.b64encode(f.read()).decode("utf-8")

print(image_base64)
```

### 方式二：使用 CLI 命令

```bash
# 在 credential-extractor 目录下
credential-extractor to-base64 image.jpg --output image.b64

# 或直接输出
credential-extractor to-base64 image.jpg
```

### 方式三：使用在线工具

将图片拖入 Base64 编码在线工具（如 https://base64.guru/encoder/image）

## 完整 Python 调用示例

```python
import base64
import requests

# 读取图片
with open("信用证.jpg", "rb") as f:
    image_base64 = base64.b64encode(f.read()).decode("utf-8")

# 构建请求
payload = {
    "skill_name": "credential-extractor",
    "params": {
        "credential_type": "信用证",
        "images": [image_base64],
        "vl_config": {
            "api_key": "__YOUR_API_KEY__",
            "api_url": "__YOUR_BASE_URL__",
            "model": "__YOUR_MODEL_NAME__"
        }
    }
}

# 发送请求
response = requests.post(
    "http://localhost:8005/skill/call",
    json=payload
)

# 解析结果
result = response.json()
if result["success"]:
    print("提取成功:", result["data"]["data"])
else:
    print("提取失败:", result["error_message"])
```

## 扩展新凭证类型

如需支持新的凭证类型，有三种方式：

### 方式一：通过 Sync Prompt API 动态同步（推荐）

通过 HTTP API 或 CLI 命令同步新增凭证类型的 Prompt 配置，无需重启服务：

```bash
credential-extractor sync-prompt --type 新类型 --prompt-file /path/to/prompt.md
```

### 方式二：手动添加 Prompt 配置

在 `skills/credential-extractor/src/prompts/` 创建 `新类型.yaml`：

```yaml
name: 新类型
prompt: |
  请从以下新类型凭证图像中提取关键信息...

output_schema:
  type: object
  properties:
    field1:
      type: string
      description: 字段1描述
```

### 方式三：创建专用 Skill

在 `skills/credential-extractor/skills/` 创建新 Skill 目录：

```
skills/新类型/
├── SKILL.yaml          # Skill 配置
└── extractor.py        # 提取实现
```

**SKILL.yaml:**

```yaml
name: 新类型提取器
credential_type: 新类型
version: 1.0.0

entry:
  module: extractor
  function: extract
```

**extractor.py:**

```python
def extract(images: list, vl_config: dict) -> dict:
    # 专用提取逻辑
    return {"success": True, "data": {...}}
```

---

## Sync Prompt API

通过 HTTP API 同步（新增/更新）凭证类型的 Prompt 配置。调用方可以将新的 prompt 保存到 `src/prompts/` 目录下，系统会自动识别该凭证类型并在后续提取中使用。

### 5. 同步 Prompt 配置（新增凭证类型）

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "sync-prompt",
    "params": {
      "credential_type": "新凭证类型",
      "prompt_content": "# 角色\n你是凭证提取专家...\n",
      "overwrite": true,
      "version": "1.0.0"
    }
  }'
```

**参数说明：**

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| credential_type | string | 是 | 凭证类型名称（如 "新凭证类型"），将保存为 `{credential_type}.md` |
| prompt_content | string | 是 | Prompt 内容（Markdown 格式），定义要提取的字段和规则 |
| overwrite | bool | 否 | 是否覆盖已存在的版本，默认 true |
| version | string | 否 | 版本号，默认 "1.0.0"。同一凭证类型可保存多个版本，版本存在且不设置 overwrite 时返回失败 |
| activate | bool | 否 | 是否立即激活该版本，默认 false。激活后提取时优先使用此版本 |

**响应（成功）：**

```json
{
  "success": true,
  "error_code": 0,
  "error_message": null,
  "data": {
    "success": true,
    "version": "1.0.0",
    "message": "已创建 Prompt: 新凭证类型 v1.0.0"
  }
}
```

**响应（已存在且未设置 overwrite）：**

```json
{
  "success": false,
  "error_code": 0,
  "error_message": "凭证类型 [新凭证类型] 的版本 1.0.0 已存在，设置 overwrite=true 以覆盖",
  "data": null
}
```

### 6. 完整示例：新增"银行回单"凭证类型

第一步：同步 Prompt 配置

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "sync-prompt",
    "params": {
      "credential_type": "银行回单",
      "prompt_content": "# 角色\n你是银行回单提取专家，请从银行回单图像中提取关键信息。\n\n## 输出格式\n请返回一个JSON对象：\n```json\n{\n  \"交易日期\": \"\",\n  \"交易金额\": \"\",\n  \"付款方名称\": \"\",\n  \"收款方名称\": \"\",\n  \"摘要\": \"\"\n}\n```",
      "overwrite": true,
      "version": "1.0.0",
      "activate": true
    }
  }'
```

第二步：使用新增的凭证类型进行提取

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "credential-extractor",
    "params": {
      "credential_type": "银行回单",
      "images": ["base64_encoded_image"],
      "vl_config": {
        "api_key": "__YOUR_API_KEY__",
        "api_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_MODEL_NAME__"
      }
    }
  }'
```

### 独立端点调用 Sync Prompt

```bash
curl -X POST http://localhost:8005/skill/sync-prompt \
  -H "Content-Type: application/json" \
  -d '{
    "credential_type": "银行回单",
    "prompt_content": "# 角色\n...\n",
    "overwrite": true,
    "version": "1.0.0",
    "activate": true
  }'
```

### Python 调用示例

```python
import requests

payload = {
    "skill_name": "sync-prompt",
    "params": {
        "credential_type": "银行回单",
        "prompt_content": "# 角色\n...\n",
        "overwrite": True,
        "version": "2.0.0"
    }
}

response = requests.post(
    "http://localhost:8005/skill/call",
    json=payload
)

result = response.json()
if result["success"]:
    print("同步成功:", result["data"]["version"])
else:
    print("同步失败:", result.get("error_message", result.get("data", {}).get("message")))
```

### CLI 调用示例

```bash
# 从文件同步
credential-extractor sync-prompt \
  --type 银行回单 \
  --prompt-file /path/to/bank_receipt_prompt.md

# 从文本同步，指定版本
credential-extractor sync-prompt \
  --type 银行回单 \
  --prompt-text "# 角色\n你是银行回单提取专家..." \
  --version 2.0.0

# 不覆盖已存在的文件
credential-extractor sync-prompt \
  --type 银行回单 \
  --prompt-file /path/to/prompt.md \
  --no-overwrite

# 同步并激活
credential-extractor sync-prompt \
  --type 银行回单 \
  --prompt-file /path/to/prompt.md \
  --version 2.0.0 \
  --activate
```

---

## Query Prompt API

通过 HTTP API 查询已保存的 Prompt 配置，支持按凭证类型和版本号筛选。

### 7. 查询所有 Prompt 配置

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "query-prompt",
    "params": {}
  }'
```

### 8. 查询指定凭证类型的 Prompt

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "query-prompt",
    "params": {
      "credential_type": "银行回单"
    }
  }'
```

### 9. 查询指定版本

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "query-prompt",
    "params": {
      "credential_type": "银行回单",
      "version": "1.0.0"
    }
  }'
```

**参数说明：**

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| credential_type | string | 否 | 凭证类型名称，不传则列出所有 |
| version | string | 否 | 版本号，不传则列出所有版本 |

**响应（成功）：**

```json
{
  "success": true,
  "error_code": 0,
  "error_message": null,
  "data": {
    "prompts": [
      {
        "credential_type": "银行回单",
        "version": "1.0.0",
        "prompt_content": "# 角色\n你是银行回单提取专家...",
        "source": "api",
        "is_active": true,
        "created_at": "2026-05-02T10:00:00",
        "updated_at": "2026-05-02T10:00:00"
      }
    ],
    "count": 1
  }
}
```

### 独立端点调用 Query Prompt

```bash
curl -X POST http://localhost:8005/skill/query-prompt \
  -H "Content-Type: application/json" \
  -d '{
    "credential_type": "银行回单",
    "version": "1.0.0"
  }'
```

### Python 调用示例

```python
import requests

payload = {
    "skill_name": "query-prompt",
    "params": {
        "credential_type": "银行回单"
    }
}

response = requests.post(
    "http://localhost:8005/skill/call",
    json=payload
)

result = response.json()
if result["success"]:
    print("查询到", result["data"]["count"], "条记录")
    for p in result["data"]["prompts"]:
        print(f"  {p['credential_type']} v{p['version']} [{p['source']}]")
else:
    print("查询失败:", result.get("error_message"))
```

### CLI 调用示例

```bash
# 列出所有
credential-extractor query-prompt

# 查询指定类型
credential-extractor query-prompt --type 银行回单

# 查询指定版本
credential-extractor query-prompt --type 银行回单 --version 1.0.0

# JSON 输出
credential-extractor query-prompt --type 银行回单 --json
```

---

## Activate Prompt API

通过 HTTP API 激活指定版本的 Prompt。每个凭证类型同时只能有一个激活版本，提取时优先使用激活的 prompt。

### 10. 激活指定版本

```bash
curl -X POST http://localhost:8005/skill/call \
  -H "Content-Type: application/json" \
  -d '{
    "skill_name": "activate-prompt",
    "params": {
      "credential_type": "银行回单",
      "version": "2.0.0"
    }
  }'
```

**参数说明：**

| 参数 | 类型 | 必填 | 说明 |
|------|------|------|------|
| credential_type | string | 是 | 凭证类型名称 |
| version | string | 是 | 要激活的版本号 |

**响应（成功）：**

```json
{
  "success": true,
  "error_code": 0,
  "error_message": null,
  "data": {
    "success": true,
    "message": "已激活 Prompt: 银行回单 v2.0.0"
  }
}
```

**响应（版本不存在）：**

```json
{
  "success": false,
  "error_code": 0,
  "error_message": null,
  "data": {
    "success": false,
    "message": "版本 v9.9.9 不存在"
  }
}
```

### 独立端点调用 Activate Prompt

```bash
curl -X POST http://localhost:8005/skill/activate-prompt \
  -H "Content-Type: application/json" \
  -d '{
    "credential_type": "银行回单",
    "version": "2.0.0"
  }'
```

### CLI 调用示例

```bash
credential-extractor activate-prompt --type 银行回单 --version 2.0.0
```

---

## 三种调用方式对比

| 方式 | 适用场景 | 说明 |
|------|----------|------|
| HTTP API | 外部系统、前端、微服务 | 通过 REST API 调用 |
| MCP 协议 | AI 编程助手 | 通过 MCP Tool 调用 |
| Python 直接 | Python 应用、脚本批处理 | 直接 import 函数调用 |