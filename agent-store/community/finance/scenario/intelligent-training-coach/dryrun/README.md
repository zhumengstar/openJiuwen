# 智能陪练可运行样板

| 中文名称 | 智能陪练可运行样板           |
| ---- | ---------------------- |
| 英文名称 | intelligent-training-coach-dryrun |

面向保险/银行/券商一线销售人员的 AI 智能陪练平台，支持模拟对练、话术推荐、阶段点评、综合复盘等完整销售培训流程，覆盖约访、寒暄、事实发现、产服讲解、异议处理、成交等全链路场景，面向保险/银行/券商一线销售人员提供完整销售培训闭环。


## 基本功能

- **学**：上传产品文档，AI 生成考点、金牌/负面话术
- **考**：场景/客户选择、SSE 流式模拟对练与考试结果
- **评估**：对话记录、AI 话术分析、阶段/综合点评与飞轮沉淀
- **管理**：客户画像 CRUD、知识文件与 NLP/IAM 配置

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 销售 Demo / 内部联调 / 验收 |
| 对应场景 | [`../`](../) `intelligent-training-coach` |
| 依赖 Agent | `../agent/workflow/`（4 个工作流：考点生成/拟客/话术推荐/细化点评） |

## 架构概览

```
前端（19 HTML 页面）  →  Flask 后端（55+ 路由）  →  Agent 工作流（4 个 JSONL）
                         ↕                              ↕
                    SQLite（加密配置）            LLM（Qwen3-32B / DeepSeek-V4-Flash）
```

**技术栈**：

- **后端**：Python 3.11 + Flask + requests + cryptography（AES-256-GCM 加密）
- **前端**：HTML5 + CSS3 + JavaScript（原生，无框架），19 页面
- **AI 引擎**：openJiuwen agent-studio（4 个工作流：考点生成/拟客/话术推荐/细化点评）
- **LLM 模型**：Qwen3-32B（拟客）、DeepSeek-V4-Flash（考点生成/话术推荐/点评）
- **存储**：SQLite（加密配置）+ JSON 文件（业务数据）

## 快速开始

```bash
# 1. 安装依赖
pip install flask requests cryptography

# 2. 配置 API 地址（编辑 api_config.json，填入工作流地址）
#    也可启动后通过前端「评估 > 模型配置」页面在线配置

# 3. 启动服务
python web_app.py

# 4. 浏览器访问
# http://127.0.0.1:5000/（任意用户名密码登录）
```

## 目录说明

| 路径 | 说明 |
|------|------|
| `web_app.py` | Flask 主应用（后端 API + 路由，55+ 路由） |
| `call_api.py` | openJiuwen agent-studio 对话客户端（IAM 鉴权 + SSE 解析） |
| `db_helper.py` | 加密配置数据库（SQLite + AES-256-GCM 加密） |
| `api_config.json` | 多环境 API 地址配置 |
| `customer_config.json` | 客户画像默认配置（3 个示例客户，已脱敏） |
| `frontend/` | 前端页面（19 HTML + 静态资源） |
| `frontend/learn/` | 学习模块（7 页面：上传/考点/知识点/金牌话术/负面话术/历史考点） |
| `frontend/exam/` | 考试模块（5 页面 + 推荐话术数据） |
| `frontend/evaluate/` | 评估模块（5 页面：对话记录/分析/综合评价/模型配置） |
| `frontend/manage/` | 管理模块（1 页面） |
| `diagrams/` | 系统架构图（2 SVG + 索引页） |
| `docs/` | 需求文档 + 前端设计文档 |
| `history_chat/` | 历史对话记录 + 分析结果（JSON） |
| `stage_feedback_result/` | 阶段点评结果（JSON） |
| `evaluation_result/` | 综合点评结果（JSON） |
| `learn_knowledge/` | 学习知识库（JSON） |

## 核心功能

| 模块 | 端点 | 说明 |
|------|------|------|
| 客户画像 | `GET/POST/PUT/DELETE /api/customer_profiles` | 客户信息 CRUD |
| 聊天记录 | `POST /api/save_chat_history`、`GET /api/get_chat_history` | 对话记录存取（支持增量/全量） |
| AI 对话 | `POST /api/exam_chat` | SSE 流式考试对话 |
| 话术推荐 | `POST /api/recommend_chat` | SSE 流式话术推荐 |
| 阶段点评 | `POST /api/stage_feedback` | 异步点评 + 轮询状态 |
| 综合点评 | `POST /api/comprehensive_feedback` | 全对话综合复盘 |
| 对话分析 | `POST /api/analyze_dialogue`、`POST /api/save_flywheel` | 对话质量分析 + 飞轮沉淀 |
| 聊天分析 | `POST /api/save_chat_analysis` | 聊天记录分析保存 |
| 知识文件 | `GET/POST /api/knowledge_files` 等 | 知识库文件管理 |
| 配置管理 | `GET/POST /api/get_nlp_config`、`/api/save_iam_config` | NLP/IAM 配置 |
| 文件上传 | `POST /api/upload`、`POST /api/cloud_upload` | 上传至 openJiuwen agent-studio |

> 完整 API 文档见 `API接口文档.md`（27 节）

## 数据存储

| 类型 | 位置 | 说明 |
|------|------|------|
| 加密配置 | `app_config.db`（SQLite） | IAM 凭据等敏感配置，AES-256-GCM 加密 |
| 加密密钥 | `.secret_keys` | AES-GCM 主密钥，首次启动自动生成，支持 90 天自动轮换 |
| 聊天记录 | `history_chat/*.json` | 对话历史与分析结果 |
| 阶段点评 | `stage_feedback_result/*.json` | 各阶段点评结果 |
| 综合点评 | `evaluation_result/*.json` | 综合评价结果 |
| 知识库 | `learn_knowledge/*.json` | 学习知识点 |

## 配置与安全

- `api_config.json` 支持多环境切换，修改 `active` 字段即可
- 也可通过前端「评估 > NLP 模型配置」页面在线修改，配置持久化到 SQLite 加密数据库
- 敏感配置（IAM 凭据、API Key）使用 AES-256-GCM 加密存储，禁止明文提交
- 演示语料已脱敏（客户画像不含真实个人信息）
- 启用 Flask-WTF CSRF 保护，所有文件访问接口使用 `os.path.basename` 防路径遍历

## 架构图

| 图表 | 文件 | 说明 |
|------|------|------|
| 系统架构图 | `diagrams/architecture.svg` | 整体架构、模块关系 |
| 流程图 | `diagrams/flow_diagram.svg` | 业务流程 |

## 测试

测试用例位于 `../testcase/` 目录，分为 UT 和 E2E 两类：

```bash
# 运行全部测试（生成 HTML 报告）
python ../testcase/run_tests.py

# 仅 UT 单元测试（无 LLM、无 HTTP 依赖）
python -m pytest ../testcase/ut -v

# 仅 E2E 端到端测试（需先启动 dryrun 服务）
python -m pytest ../testcase/e2e -v
```

HTML 测试报告自动生成至 `../testcase/reports/test_report.html`。

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/workflow/` |
| workshop Skill/MCP/Tool | `../../../workshop/…` |
| 测试用例 | `../testcase/` |
| 部署指导 | `../doc/DryRun部署指导.docx` |
