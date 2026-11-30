# 凭证信息提取器 - Spec

## 1. 数据模型

### 1.1 入参模型

```python
from pydantic import BaseModel, Field
from typing import List, Optional

class VLConfig(BaseModel):
    """VL 模型配置"""
    api_key: str = Field(..., description="API 密钥")
    api_url: str = Field(..., description="API 端点 URL")
    model: str = Field(..., description="模型名称")
    timeout: int = Field(default=60, description="请求超时秒数")
    max_retries: int = Field(default=0, description="最大重试次数")

class ExtractRequest(BaseModel):
    """提取请求入参"""
    credential_type: str = Field(..., description="凭证类型，如 '信用证'、'发票'")
    images: List[str] = Field(..., description="凭证图片列表，Base64 编码")
    vl_config: VLConfig = Field(..., description="VL 模型配置")
```

### 1.2 出参模型

```python
class MatchedStatus(BaseModel):
    """匹配状态"""
    matched_skill: bool = Field(default=False, description="是否匹配到专用 Skill")
    matched_prompt: bool = Field(default=False, description="是否匹配到配置 Prompt")
    credential_type: str = Field(..., description="使用的凭证类型")

class ExtractResult(BaseModel):
    """提取结果"""
    success: bool = Field(..., description="是否成功")
    data: Optional[dict] = Field(default=None, description="提取的数据，结构由 prompt schema 定义")
    matched_status: MatchedStatus = Field(..., description="匹配状态")
    error_code: Optional[int] = Field(default=None, description="错误码，失败时返回")
    error_message: Optional[str] = Field(default=None, description="错误描述，失败时返回")
```

### 1.3 错误码定义

| 错误码 | 含义 | 场景 |
|--------|------|------|
| 1001 | 参数校验失败 | credential_type 为空、images 为空等 |
| 1002 | Base64 解码失败 | 图片 Base64 格式不正确 |
| 1003 | 配置加载失败 | Prompt 配置文件格式错误 |
| 1004 | Skill 调用失败 | 专用 Skill 执行异常 |
| 1005 | VL 模型调用失败 | API 请求失败、超时等 |
| 1006 | VL 模型响应异常 | 返回数据格式不符合预期 |

## 2. 接口规范

### 2.1 Python 函数接口

```python
from credential_extractor import extract

# 调用方式
result = extract(
    credential_type="信用证",
    images=["base64_str_1", "base64_str_2"],
    vl_config={
        "api_key": "__YOUR_API_KEY__",
        "api_url": "__YOUR_BASE_URL__",
        "model": "__YOUR_MODEL_NAME__"
    }
)

# 返回结构
{
    "success": True,
    "data": {
        "lc_number": "LC12345",
        "applicant": "示例公司",
        ...
    },
    "matched_status": {
        "matched_skill": True,
        "matched_prompt": False,
        "credential_type": "信用证"
    }
}
```

### 2.2 CLI 命令接口

```bash
# 基本用法
credential-extractor extract --type 信用证 --images img1.b64,img2.b64 --vl-api-key __YOUR_API_KEY__ --vl-url __YOUR_BASE_URL__ --vl-model __YOUR_MODEL_NAME__

# 使用配置文件
credential-extractor extract --config request.yaml

# 查看支持的凭证类型
credential-extractor list-types

# 输出为 JSON 文件
credential-extractor extract --type 发票 --images img.b64 ... --output result.json
```

### 2.3 MCP Tool 接口

```typescript
// Tool 定义
{
  name: "extract_credential_info",
  description: "提取凭证图像中的关键信息。支持多种凭证类型，返回结构化数据和匹配状态。",
  inputSchema: {
    type: "object",
    properties: {
      credential_type: { type: "string", description: "凭证类型" },
      images: { type: "array", items: { type: "string" }, description: "Base64 编码的图片列表" },
      vl_config: {
        type: "object",
        properties: {
          api_key: { type: "string" },
          api_url: { type: "string" },
          model: { type: "string" }
        },
        required: ["api_key", "api_url", "model"]
      }
    },
    required: ["credential_type", "images", "vl_config"]
  }
}
```

## 3. 配置文件格式

### 3.1 Prompt 配置文件（prompts/*.yaml）

```yaml
# prompts/信用证.yaml
name: 信用证
version: 1.0.0
description: 信用证凭证信息提取配置
author: system

# Prompt 定义
prompt: |
  请从以下信用证图像中提取关键信息。
  请以 JSON 格式返回，包含以下字段：
  - lc_number: 信用证编号
  - applicant: 申请人
  - beneficiary: 受益人
  - issuing_bank: 开证行
  - amount: 金额
  - currency: 货币
  - issue_date: 开证日期
  - expiry_date: 有效期
  - terms: 关键条款摘要

  图像内容：

# 输出 Schema
output_schema:
  type: object
  properties:
    lc_number:
      type: string
      description: 信用证编号
    applicant:
      type: string
      description: 申请人名称
    beneficiary:
      type: string
      description: 受益人名称
    issuing_bank:
      type: string
      description: 开证银行
    amount:
      type: string
      description: 金额
    currency:
      type: string
      description: 货币类型
    issue_date:
      type: string
      description: 开证日期
    expiry_date:
      type: string
      description: 有效期
    terms:
      type: string
      description: 关键条款摘要
  required:
    - lc_number
    - applicant
    - amount

# 示例（可选）
examples:
  - input: "信用证图像示例"
    output:
      lc_number: "LC20240001"
      applicant: "示例贸易公司"
      beneficiary: "示例进出口公司"
      amount: "50000"
      currency: "USD"
```

### 3.2 默认 Prompt 配置（prompts/default.yaml）

```yaml
name: default
version: 1.0.0
description: 默认保底 Prompt，用于未匹配到专用处理逻辑的凭证类型

prompt: |
  请从以下凭证图像中提取关键信息。
  请以 JSON 格式返回，包含以下通用字段：
  - document_type: 文档类型（识别出的凭证类型）
  - document_number: 文档编号
  - issue_date: 发出日期
  - parties: 相关方信息（申请人、受益人等）
  - amount: 金额（如有）
  - key_content: 关键内容摘要

  图像内容：

output_schema:
  type: object
  properties:
    document_type:
      type: string
      description: 文档类型
    document_number:
      type: string
      description: 文档编号
    issue_date:
      type: string
      description: 发出日期
    parties:
      type: array
      items:
        type: object
        properties:
          role: { type: string }
          name: { type: string }
    amount:
      type: string
      description: 金额
    key_content:
      type: string
      description: 关键内容摘要
```

## 4. Skill 接口约定

### 4.1 专用 Skill 目录结构

```
skills/
└── credit-letter/          # Skill 名称 = 凭证类型
    ├── SKILL.yaml          # Skill 配置（必需）
    ├── extractor.py        # 提取逻辑（可选）
    └── README.md           # 说明文档（可选）
```

### 4.2 SKILL.yaml 格式

```yaml
# skills/credit-letter/SKILL.yaml
name: 信用证
credential_type: 信用证    # 匹配的凭证类型（必需）
version: 1.0.0
description: 信用证专用提取 Skill

# 入口配置
entry:
  module: extractor        # Python 模块名
  function: extract        # 函数名

# 接口定义
interface:
  input:
    images: List[str]      # Base64 图片列表
    vl_config: VLConfig    # VL 配置
  output:
    success: bool
    data: dict
    error_code: Optional[int]
    error_message: Optional[str]
```

### 4.3 Skill 提取函数签名

```python
# skills/credit-letter/extractor.py
from typing import List
from pydantic import BaseModel

def extract(images: List[str], vl_config: dict) -> dict:
    """
    信用证专用提取函数

    Args:
        images: Base64 编码的图片列表
        vl_config: VL 模型配置字典

    Returns:
        {
            "success": bool,
            "data": dict,
            "error_code": Optional[int],
            "error_message": Optional[str]
        }
    """
    # 实现提取逻辑
    pass
```

## 5. 核心处理流程

```mermaid
flowchart TD
    A[接收请求] --> B[参数校验]
    B --> C{校验通过?}
    C -->|否| D[返回错误码 1001]
    C -->|是| E[扫描 Skills 目录]
    E --> F{匹配 Skill?}
    F -->|是| G[加载 Skill 配置]
    G --> H[调用 Skill 入口函数]
    H --> I{调用成功?}
    I -->|否| J[返回错误码 1004]
    I -->|是| K[组装结果]
    F -->|否| L[扫描 Prompts 目录]
    L --> M{匹配 Prompt?}
    M -->|是| N[加载 Prompt 配置]
    M -->|否| O[加载默认 Prompt]
    N --> P[调用 VL 模型]
    O --> P
    P --> Q{调用成功?}
    Q -->|否| R[返回错误码 1005/1006]
    Q -->|是| S[解析响应]
    S --> K
    K --> T[返回结果]
```

## 6. 日志规范

### 6.1 日志级别
- INFO: 正常处理流程
- WARNING: 未匹配到 Prompt/Skill
- ERROR: 调用失败、异常
- DEBUG: 详细调试信息

### 6.2 日志格式
```
[%(asctime)s] %(levelname)s | %(name)s | %(message)s
```

### 6.3 日志文件
- 位置: `logs/credential_extractor.log`
- 滚动: 每天一个文件，保留 7 天

## 7. 测试规范

### 7.1 单元测试
- `test_core.py`: 核心框架逻辑
- `test_config_loader.py`: 配置加载
- `test_skill_registry.py`: Skill 注册
- `test_vl_client.py`: VL 客户端

### 7.2 集成测试
- `test_extract_flow.py`: 完整提取流程
- `test_mcp.py`: MCP 服务测试

### 7.3 测试用例覆盖
| 场景 | 测试内容 |
|------|----------|
| 正常流程 | 匹配 Skill、匹配 Prompt、使用默认 |
| 参数异常 | 空 credential_type、空 images |
| Base64 异常 | 无效 Base64 字符串 |
| VL 调用失败 | API 错误、超时、响应异常 |
| Skill 调用失败 | Skill 不存在、执行异常 |

## 8. 依赖清单

```txt
# requirements.txt
pydantic>=2.0.0
pyyaml>=6.0
httpx>=0.24.0
fastmcp>=0.1.0
loguru>=0.7.0
click>=8.0.0
pytest>=7.0.0
```

## 9. 验收标准

| 标准 | 验证方式 |
|------|----------|
| Python 函数调用正常 | pytest 单元测试通过 |
| CLI 命令执行正常 | 手动执行测试命令 |
| MCP 服务响应正常 | MCP Inspector 验证 |
| Skill 扫描正确 | 测试 Skill 目录存在时被发现 |
| Prompt 加载正确 | 测试配置文件加载 |
| 错误码返回正确 | 测试各异常场景 |
| 日志记录正确 | 检查日志文件输出 |