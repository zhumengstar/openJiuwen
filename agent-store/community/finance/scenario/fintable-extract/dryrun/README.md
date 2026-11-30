# 财报目录提取工具 (fintable-extract)


| 中文名称 | 财报目录提取可运行样板             |
| ---- | ----------------------- |
| 英文名称 | fintable-extract-dryrun |

PDF 财报智能解析工具：上传 PDF → 提取目录树 → 选择章节 → 导出表格。

## 基本功能

- 上传 PDF，正则或 LLM 增强模式提取 1–5 层目录树（含页码范围）
- 勾选章节后提取页内表格（pdfplumber + camelot 双引擎）
- 基于 PDF SHA-256 缓存解析结果；选中章节/表格可导出 JSON

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 财报分析人员、数据抽取工程师 |
| 典型触发 | 上传 PDF 财报，提取目录并选择章节导出表格 |
| 金融子域 | 财报解析（[`../`](../) `fintable-extract`） |
| 输入 | PDF 文件、章节选择、是否启用 LLM/深度层级 |
| 输出 | 目录树 JSON、章节表格 JSON |

## 架构概览

```
前端页面（frontend/index.html、app.js）
   →  Flask 后端 REST API（backend/app.py）
   →  目录解析引擎（../agent/doc_indexer/）
   →  表格提取引擎（backend/table_extractor.py，pdfplumber + camelot）
   →  可选大模型增强（OpenAI 兼容接口，未配置时降级为纯正则模式）
```

## 功能概览

| 功能 | 说明 |
|------|------|
| PDF 目录提取 | 正则扫描全文，自动识别章节/小节层级，提取页码范围 |
| AI 增强模式 | 可选 LLM 优化章节层级关系（需配置模型 API） |
| 深度控制 | 支持 1-5 层目录提取，层级越深耗时越长 |
| 表格提取 | 勾选章节后自动提取页内表格，支持 pdfplumber + camelot 双引擎 |
| 缓存复用 | 基于 PDF SHA-256 缓存解析结果，重复上传同文件直接返回 |
| 导出 | 选中章节 / 提取的表格均可导出 JSON |

## 目录说明

```
dryrun/
├── README.md
├── requirements.txt          # 生产依赖
├── .env.example              # 模型配置样例（.env 不入库）
├── start.sh / start.ps1      # 启动脚本
├── backend/
│   ├── app.py                # Flask 主程序
│   ├── config.py             # 配置加载
│   └── table_extractor.py    # 表格提取引擎
└── frontend/
    ├── index.html            # 前端页面
    ├── app.js                # 前端逻辑
    └── core.css              # 样式
```

测试用例位于场景根目录 `../testcase/{ut,e2e}/`。

依赖的外部模块：
```
agent/doc_indexer/            # PDF 目录解析引擎
├── __init__.py
└── page_index.py
```

## 快速开始

### 环境要求

- Python >= 3.10
- Node.js >= 18（仅代码扫描需要）

### 安装与启动

```bash
cd community/finance/dryrun/fintable-extract

# 安装依赖
pip install -r requirements.txt

# 配置模型（可选，正则模式不需要）
cp .env.example .env   # 编辑 .env 填写 model_api_key 等

# 启动
python backend/app.py
```

浏览器访问 **http://localhost:5100**。

### 运行测试

```bash
# 单元测试（无需 LLM / 网络）
pip install -r testcase/ut/requirements-dev.txt
pytest testcase/ut -v

# 端到端测试（生成 sample PDF 验证全链路）
pip install -r testcase/e2e/requirements-dev.txt
pytest testcase/e2e -v
```

## API 接口

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/` | 前端页面 |
| GET | `/api/health` | 健康检查 |
| POST | `/api/pdf/extract-toc` | 上传 PDF，提取目录树 |
| POST | `/api/pdf/extract-tables` | 提取指定章节的表格 |

### `POST /api/pdf/extract-toc`

请求: `multipart/form-data`
- `file`: PDF 文件
- `use_llm`: `"true"` / `"false"`（默认 `"true"`）
- `max_depth`: 1-5（默认 5）
- `force`: `"true"` 忽略缓存重新解析

响应:
```json
{
  "code": 200,
  "from_cache": false,
  "file_hash": "abc123...",
  "data": {
    "doc_name": "report.pdf",
    "structure": [
      {
        "title": "第一节 释义",
        "node_id": "0001",
        "start_page": 10,
        "end_page": 13,
        "nodes": [
          { "title": "一、普通术语", "node_id": "0002", "start_page": 10, "end_page": 11, "nodes": [] }
        ]
      }
    ]
  }
}
```

### `POST /api/pdf/extract-tables`

请求: `application/json`
```json
{
  "file_hash": "abc123...",
  "chapters": [
    { "title": "第一节 释义", "start_page": 10, "end_page": 13 }
  ]
}
```

响应:
```json
{
  "code": 200,
  "data": [
    {
      "title": "第一节 释义",
      "start_page": 10, "end_page": 13,
      "table_count": 2,
      "tables": [
        {
          "page": 12, "end_page": 12,
          "columns": 4, "row_count": 8,
          "headers": ["项目", "金额", "占比", "变动"],
          "rows": [["营收", "1000", "50%", "+10%"], ...],
          "method": "pdfplumber"
        }
      ]
    }
  ]
}
```

## 模型配置

在 `.env` 中配置（参考 `.env.example` 配置）：

```
model_api_key = # 从环境变量或本地 .env 注入，勿写入明文
model_api_base = "__YOUR_BASE_URL__"
model_name = "__YOUR_MODEL_NAME__"
```

未配置时自动降级为纯正则模式，无需 API Key。

## 混合模式

LLM 模式下，系统会自动检测页码缺失并启动混合模式：

1. LLM 提取章节结构
2. 正则扫描获取精确页码
3. 按标题相似度匹配合并

确保目录树始终包含页码，表格提取正常工作。

## 技术栈

| 层 | 技术 |
|------|------|
| 前端 | 原生 JS / Bootstrap 5 / Font Awesome 6 |
| 后端 | Flask / PyMuPDF / pdfplumber / camelot |
| 测试 | pytest |
| 扫描 | harness-gate-scan (PII + Gate rules) |

## 配置与安全

- 模型配置仅放在 `.env`（参考 `.env.example`），禁止提交 API Key；未配置时自动降级为纯正则模式
- 上传的 PDF 与解析结果均落本地缓存，演示语料须脱敏
- 端口等运行参数通过 `.env` 或启动脚本覆盖

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/` |
| workshop Skill/MCP/Tool | 无引用 |

## 开源协议

本项目采用 [Apache License 2.0](../../../LICENSE)，与 openJiuwen 主仓库保持一致。

Copyright 2026 openJiuwen Contributors
