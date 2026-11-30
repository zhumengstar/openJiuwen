# 凭证信息提取器 (credential-extractor)

通用凭证图像信息提取框架，支持多种凭证类型的智能信息提取。

## 特性

- 🔄 **三层处理架构**: 专用 Skill → 配置 Prompt → 默认 Prompt
- 📦 **多种调用方式**: Python 函数、CLI 命令、MCP 服务
- 🎯 **精确匹配**: 凭证类型精确匹配配置
- 🔧 **配置驱动**: YAML 配置文件定义提取规则
- 📂 **自动发现**: 目录扫描自动发现 Skill 和配置
- 📝 **日志记录**: 完整的文件日志支持
- ❌ **错误处理**: 标准化错误码和描述

## 安装

```bash
pip install -e .
```

或直接安装依赖：

```bash
pip install -r requirements.txt
```

## 快速开始

### Python 函数调用

```python
from credential_extractor import extract

result = extract(
    credential_type="信用证",
    images=["base64_encoded_image"],
    vl_config={
        "api_key": "__YOUR_API_KEY__",
        "api_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_MODEL_NAME__"
    }
)

print(result)
# 输出: {"success": True, "data": {...}, "matched_status": {...}}
```

### CLI 命令调用

```bash
# 查看支持的凭证类型
credential-extractor list-types

# 执行提取（直接使用图片文件路径）
credential-extractor extract \
  --type 信用证 \
  --images /path/to/lc.jpg,/path/to/lc2.png \
  --vl-api-key __YOUR_API_KEY__ \
  --vl-url __YOUR_BASE_URL__ \
  --vl-model __YOUR_MODEL_NAME__ \
  --output result.json

# 使用 Base64 文件
credential-extractor extract \
  --type 信用证 \
  --images image.b64 \
  --vl-api-key __YOUR_API_KEY__ \
  ...

# 直接传入 Base64 字符串
credential-extractor extract \
  --type 信用证 \
  --images iVBORw0KGgoAAAANSUhEUgAA... \
  --vl-api-key __YOUR_API_KEY__ \
  ...

# 将图片转换为 Base64（辅助命令）
credential-extractor to-base64 image.jpg
credential-extractor to-base64 img1.jpg,img2.png --output ./base64/
credential-extractor to-base64 img1.jpg,img2.png --combine --output images.b64

# 使用配置文件
credential-extractor extract-with-config config.yaml
```

### MCP 服务调用

启动 MCP 服务：

```bash
python -m credential_extractor.mcp_server
```

MCP 工具：

- `extract_credential_info`: 提取凭证信息
- `list_credential_types`: 列出支持的凭证类型

## 项目结构

```
credential-extractor/
├── src/
│   ├── credential_extractor/
│   │   ├── __init__.py         # 入口模块
│   │   ├── core.py             # 核心框架
│   │   ├── models.py           # 数据模型
│   │   ├── config_loader.py    # 配置加载
│   │   ├── skill_registry.py   # Skill 注册
│   │   ├── vl_client.py        # VL 客户端
│   │   ├── cli.py              # CLI 工具
│   │   └── mcp_server.py       # MCP 服务
│   └── prompts/                 # Prompt 配置
│       ├── default.yaml        # 默认 Prompt
│       └── 信用证.yaml         # 信用证配置
├── skills/                      # 专用 Skill
│   └── credit-letter/          # 信用证 Skill
│       ├── SKILL.yaml          # Skill 配置
│       └── extractor.py        # 提取实现
├── tests/                       # 测试代码
└── docs/                        # 文档
```

## 配置文件格式

### Prompt 配置 (prompts/*.yaml)

```yaml
name: 信用证
version: 1.0.0
description: 信用证凭证信息提取配置

prompt: |
  请从以下信用证图像中提取关键信息...
  图像内容：

output_schema:
  type: object
  properties:
    lc_number:
      type: string
      description: 信用证编号
    applicant:
      type: string
      description: 申请人名称
```

### Skill 配置 (skills/*/SKILL.yaml)

```yaml
name: 信用证专用提取器
credential_type: 信用证
version: 1.0.0

entry:
  module: extractor
  function: extract
```

## 处理流程

```mermaid
flowchart TD
    A[接收请求] --> B{匹配 Skill?}
    B -->|是| C[调用专用 Skill]
    B -->|否| D{匹配 Prompt?}
    D -->|是| E[使用配置 Prompt]
    D -->|否| F[使用默认 Prompt]
    C --> G[调用 VL 模型]
    E --> G
    F --> G
    G --> H[返回结果]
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

## 扩展新凭证类型

### 方式一：添加 Prompt 配置

在 `src/prompts/` 目录下创建 `新类型.yaml`：

```yaml
name: 新类型
prompt: |
  请从以下新类型凭证图像中提取...

output_schema:
  type: object
  properties: ...
```

### 方式二：创建专用 Skill

在 `skills/` 目录下创建新 Skill：

1. 创建目录 `skills/新类型/`
2. 创建 `SKILL.yaml` 配置文件
3. 创建 `extractor.py` 实现文件

## 测试

```bash
pytest tests/
```

## 许可证

MIT License