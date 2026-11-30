# PDF Parser Skill

## 概述

PDF 确认单解析器技能包，采用 **两阶段流水线** 从信托公司的申购/赎回确认单 PDF 中提取结构化数据：

1. **第一阶段（base_parser.py）**：PDF 原始数据提取 —— 将 PDF/ZIP 中的文本和表格提取为 `PDF原始数据.json`
2. **第二阶段（ai_extractor.py）**：AI 结构化数据提取 —— 读取上一步的 JSON，通过大模型提取关键字段，输出 `AI提取数据.json`

两个阶段通过中间文件解耦，可独立运行，便于调试和复用。

## 目录结构

```
pdf-parser/
├── SKILL.md                       # 技能说明文档
├── config/                        # 配置目录
│   ├── ai_config.yaml             # AI 模型与提示词配置（可入库）
│   ├── .env                       # 敏感配置（API Key，不入库）
│   └── .env.example               # 环境变量模板
├── scripts/                       # 脚本目录
│   ├── __init__.py
│   ├── base_parser.py             # 基础解析器（PDF/ZIP → 原始 JSON）
│   ├── confirmation_parser.py     # 旧版解析器（基于正则，已不推荐）
│   └── ai_extractor.py            # AI 数据提取器（原始 JSON → 结构化 JSON）
├── assets/                        # 资源文件（预留）
└── tests/                         # 测试文件
    ├── test_data.py
    ├── test_edge_cases.py
    ├── test_full_flow.py
    └── test_zip_extraction.py
```

## 快速开始

### 完整流水线（推荐）

```bash
# 第一阶段：扫描目录下所有 PDF（含 ZIP 内 PDF），提取原始数据
python scripts/base_parser.py ./attachments -o ./output

# 第二阶段：AI 提取结构化字段
python scripts/ai_extractor.py ./output/PDF原始数据.json -o ./output
```

### 输出文件

| 文件 | 生成阶段 | 说明 |
|------|----------|------|
| `PDF原始数据.json` | base_parser | 每个 PDF 的页面文本与表格（本地解析，无 AI 调用） |
| `AI提取数据.json` | ai_extractor | 每个文档的结构化字段（调用大模型） |

---

## 第一阶段：base_parser.py

PDF 解析基础类，提供 ZIP 解压、PDF 解析、批量解析三类能力。

### CLI 用法

```bash
python scripts/base_parser.py <input_dir> [-o 输出目录]
```

| 参数 | 短选项 | 默认值 | 说明 |
|------|--------|--------|------|
| `input_dir` | - | （必填） | 输入目录（递归扫描 PDF 和 ZIP） |
| `--output-dir` | `-o` | 等于 `input_dir` | 输出目录 |

### 输出格式（PDF原始数据.json）

JSON 数组，每个元素结构：

```json
{
  "id": "sha256(relative_path)",
  "file_name": "xxx.pdf",
  "relative_path": "相对输入目录的路径",
  "source": "direct | zip:相对zip路径",
  "pages": [
    {"page_num": 1, "text": "...", "tables": [[...]]}
  ],
  "text": "全部页面文本拼接",
  "tables": [[...]]
}
```

### BasePDFParser 主要方法

| 方法 | 说明 |
|------|------|
| `extract_raw_data(pdf_path)` | 解析单个 PDF，返回文本与表格 |
| `parse_all_pdfs_to_json(input_dir, output_dir)` | 批量解析目录（含 ZIP），输出 `PDF原始数据.json` |
| `extract_zip(zip_path, output_dir, extensions)` | 解压 ZIP（含路径穿越防护） |
| `list_zip_contents(zip_path, extensions)` | 列出 ZIP 内文件 |
| `extract_field(text, patterns)` | 正则批量提取字段 |
| `extract_table_records(tables, columns)` | 二维表格转字典列表 |

---

## 第二阶段：ai_extractor.py

读取 `PDF原始数据.json`，通过 OpenAI 兼容接口调用大模型，对每个 PDF 单元进行结构化字段提取。

### CLI 用法

```bash
python scripts/ai_extractor.py <input_json> [-o 输出目录] [--config YAML路径] \
    [--api-key KEY] [--base-url URL] [--model 名称]
```

| 参数 | 短选项 | 默认值 | 说明 |
|------|--------|--------|------|
| `input_json` | - | （必填） | `PDF原始数据.json` 文件路径 |
| `--output-dir` | `-o` | 输入文件同目录 | 输出目录 |
| `--config` | - | `config/ai_config.yaml` | AI 配置文件路径（YAML） |
| `--api-key` | - | 来自 `.env` | AI API Key（覆盖 `.env`） |
| `--base-url` | - | 来自 YAML / `.env` | API Base URL（覆盖 YAML / `.env`） |
| `--model` | - | 来自 YAML / `.env` | 模型名称（覆盖 YAML / `.env`） |

### 输出格式（AI提取数据.json）

JSON 数组，每个元素结构：

```json
{
  "id": "sha256哈希",
  "file_name": "xxx.pdf",
  "relative_path": "相对路径",
  "source": "direct | zip:xxx.zip",
  "status": "success | skipped | parse_error | error",
  "data": {
    "doc_type": "申购确认单 | 赎回确认书 | ...",
    "issuer": "发行机构",
    "data": { ... 各业务字段 ... }
  },
  "error": "...",
  "raw_response": "..."
}
```

- `status=success`：`data` 有值，`error`/`raw_response` 不存在
- `status=skipped`：PDF 文本为空，跳过 AI 调用
- `status=parse_error`：AI 返回但 JSON 解析失败，保留 `raw_response`
- `status=error`：调用异常

### AIClient

OpenAI 兼容的 AI 客户端封装。

| 方法 | 说明 |
|------|------|
| `__init__(api_key, base_url, model, temperature=0.1, max_tokens=4096, retry=3)` | 初始化配置（延迟创建客户端） |
| `chat(system_prompt, user_content, ...)` | 调用大模型；强制 `response_format={"type":"json_object"}`；带指数退避重试 |

### AIDataExtractor

AI 数据提取器，封装"批量调用 + 结果聚合"逻辑。

| 方法 | 说明 |
|------|------|
| `__init__(ai_client, prompts)` | 接收客户端和提示词配置 |
| `build_user_message(pdf_unit)` | 将 PDF 单元格式化为用户消息 |
| `extract_one(pdf_unit)` | 提取单个 PDF |
| `extract_from_json(input_json_path, output_dir)` | 批量入口，输出 `AI提取数据.json` |

---

## 配置管理

配置分两层：YAML 管"非敏感参数 + 提示词"（可入库），`.env` 管"敏感 API Key"（不入库）。

### 配置优先级

```
命令行参数  >  环境变量(.env)  >  YAML 配置(ai_config.yaml)  >  代码默认值
```

| 配置项 | 命令行 | 环境变量 | YAML 字段 | 默认值 |
|--------|--------|----------|-----------|--------|
| `api_key` | `--api-key` | `AI_API_KEY` | - | （空） |
| `base_url` | `--base-url` | `AI_BASE_URL` | `model.base_url` | （空） |
| `model` | `--model` | `AI_MODEL` | `model.model` | （空） |
| `temperature` | - | - | `model.temperature` | `0.1` |
| `max_tokens` | - | - | `model.max_tokens` | `4096` |
| `retry` | - | - | `model.retry` | `3` |
| `prompts.*` | - | - | `prompts.*` | - |

### ai_config.yaml 结构

```yaml
model:
  base_url: ""                            # 支持 DeepSeek / 通义千问 / OpenAI / MiniMax
  model: ""                               # deepseek-chat / qwen-plus / gpt-4o-mini 
  temperature: 0.1
  max_tokens: 4096
  retry: 3

prompts:
  system_prompt: |            # 系统提示词，定义提取规则与输出 JSON 结构
    ...
  user_message_template: |    # 用户消息模板，支持 {file_name} {text} {tables_text}
    ...
  no_tables_text: "(无表格)"  # 无表格时的占位文本
```

### .env（敏感信息，不入库）

```env
AI_API_KEY=__YOUR_API_KEY__             # 必填
AI_BASE_URL=__YOUR_BASE_URL__       # 可选，覆盖 YAML
AI_MODEL=__YOUR_MODEL__                   # 可选，覆盖 YAML
```

---

## AI 提取的字段

`AI提取数据.json` 中 `data.data` 包含以下业务字段：

| 字段 | 说明 |
|------|------|
| `confirmation_no` | 确认单编号 |
| `confirmation_date` | 确认日期 |
| `management_name` | 管理人名称 |
| `product_name` | 产品名称 |
| `product_code` | 产品代码 |
| `trade_date` | 交易日期 |
| `nav` | 单位净值 |
| `subscription_amount` | 申购金额 |
| `subscription_fee` | 申购手续费 |
| `subscription_shares` | 申购份额 |
| `redemption_amount` | 赎回金额 |
| `redemption_fee` | 赎回手续费 |
| `redemption_shares` | 赎回份额 |
| `net_amount` | 净额 |
| `shares_balance` | 份额余额 |
| `bank_name` | 银行名称 |
| `channel` | 销售渠道 |

---

## 依赖安装

```bash
pip install pdfplumber openai pyyaml python-dotenv
```

| 依赖 | 用途 | 软依赖? |
|------|------|---------|
| `pdfplumber` | PDF 文本与表格提取 | 是（缺失时返回错误提示） |
| `openai` | 调用 OpenAI 兼容 API | 是（缺失时抛 ImportError） |
| `pyyaml` | 解析 YAML 配置 | 是（缺失时抛 ImportError） |
| `python-dotenv` | 加载 .env 环境变量 | 是（缺失时静默跳过） |

---

## 注意事项

1. **PDF 类型**：需为文本型 PDF，扫描件可能无法解析（建议先用 OCR 处理）
2. **ZIP 解压**：含路径穿越防护，解压目标必须在指定输出目录内
3. **AI 调用**：强制 JSON 输出模式，带指数退避重试（`2^attempt` 秒）
4. **临时目录**：`parse_all_pdfs_to_json` 使用 `try/finally` 确保清理
5. **配置安全**：`.env` 含敏感信息，已通过 `.gitignore` 排除
6. **旧版解析器**：`confirmation_parser.py` 基于正则，依赖已移除的 `parsers/` 子目录，不再推荐使用，请使用 AI 提取流程
