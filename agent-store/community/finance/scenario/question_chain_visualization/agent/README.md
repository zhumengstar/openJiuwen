# 问题链可视化智能体

| 中文名称 | 问题链可视化智能体 |
| ---- | ---- |
| 英文名称 | question_chain_visualization-agent |

基于 **openjiuwen PregelGraph + React Flow + dagre** 构建的深度研究智能体。输入话题后自动拆解为递进式子问题链，多引擎搜索、LLM 分析、知识缺口识别，并通过 **dagre 层次布局 + React Flow** 画布实时可视化整个过程。

## 基本功能

- **智能拆解** — LLM 将话题拆解为 3-4 层递进子问题，由浅入深
- **多引擎搜索** — Tavily (优先) → DuckDuckGo → Bing，自动 fallback
- **实时分析** — 每层搜索后自动分析结论，标记"结论明确"或"结论待完善"
- **知识缺口** — 识别信息不足的方向，自动生成更深层后续问题
- **可视化画布** — React Flow 贝塞尔曲线连线，节点状态色动态变化，支持缩放导航
- **节点展开** — 点击节点主体展开/收起结论摘要，白色背景隔离区清晰展示
- **详情抽屉** — 点击节点右上角图标，右侧滑入展示结论、缺口、来源；底部支持父/子节点一键跳转
- **画布同步** — 切换详情节点时画布自动定位并高亮对应节点
- **实时推送** — SSE 实时推送研究进度和节点状态到前端
- **前端配置** — 支持在 Web 界面直接配置 LLM 模型、API Key、搜索参数等，热更新到 `.env`
- **Tavily 额度** — 配置额度查询接口后，搜索配置面板可显示已使用/总额度
- **报告导出** — 支持 Markdown / Word / PDF / HTML 四种格式导出完整研究报告
- **问题链交互** — 支持问题链窗口最大化/最小化，对未深入研究节点可手动触发深入搜索
- **智能容错** — Tavily API Key 连续出错 5 次后自动弹窗提醒，并自动切换至其他搜索引擎继续研究

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 深度研究对话与分析入口：输入话题，产出问题链与研究结论 |
| 触发方式 | Web 页面（前端）或 HTTP API / SSE（`/api/research/*`） |
| 输入 | 研究话题文本、模型与搜索服务配置（`.env` 或前端配置面板） |
| 输出 | 问题链节点与状态事件、研究结论、来源列表、可导出的研究报告 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `backend/` | FastAPI 服务、openjiuwen PregelGraph 工作流、DeepResearchAgent 与 ReActResearchAgent 封装 |
| 场景 Skill 引用声明 | `../skills/*.ref.yaml` | 5 个原子 Skill：topic-decompose / web-search / result-analyze / gap-detect / report-generate，指向 workshop 真源 |
| 前端界面 | `frontend/` | React + Vite：问题链画布、配置面板、报告导出 |
| workshop 精品真源 | `community/finance/workshop/skills/question-chain-visualization/` | 上述 5 个原子 Skill 的实现真源 |
| 本目录引用声明 | `../skills/*.ref.yaml` | 声明依赖的 workshop Skill 真源 |
| 验收 | `backend/` + `frontend/` 本地联调 | 通过 REST / SSE 接口与页面操作验收 |

## 目录结构

```
agent/
├── backend/
│   ├── main.py                  # FastAPI 入口 + SSE 端点 + 导出接口
│   ├── research_graph.py        # openjiuwen PregelGraph 核心编排
│   ├── agent_store.py           # Agent Store 注册中心（Agent + Tool）
│   ├── config.py                # 环境配置（支持热更新 + 分类管理）
│   ├── database.py              # 任务数据库
│   ├── .env                     # 环境变量（需自行创建）
│   ├── .env.example             # 环境变量模板
│   ├── requirements.txt         # Python 依赖
│   ├── agents/
│   │   ├── decomposer.py        # 问题拆解 Agent
│   │   ├── searcher.py          # 多引擎搜索 Agent (Tavily/DDG/Bing)
│   │   ├── analyzer.py          # 结果分析 Agent
│   │   ├── gap_detector.py      # 知识缺口检测 Agent
│   │   ├── report_generator.py  # 研究报告生成 Agent
│   │   └── deep_research_agent.py # DeepResearchAgent 封装（BaseAgent）
│   ├── models/
│   │   └── schemas.py           # Pydantic 数据模型
│   ├── prompts/                 # 系统提示词（Markdown，按 agent 拆分）
│   │   ├── analyzer_system.md
│   │   ├── analyzer_no_material_system.md
│   │   ├── report_generator_system.md
│   │   ├── decomposer_system.md
│   │   ├── gap_detector_system.md
│   │   ├── search_keywords_system.md
│   │   └── react_research_system.md
│   └── utils/
│       ├── openjiuwen_llm.py    # openjiuwen LLM 调用封装（call_llm/structured）
│       ├── event_emitter.py     # SSE 事件管理器
│       ├── exporters.py         # 报告导出（md/docx/pdf/html）
│       ├── scorer.py            # 搜索结果评分
│       └── token_estimator.py   # Token 估算
├── frontend/
│   ├── src/
│   │   ├── App.jsx              # 主应用 + SSE 事件处理 + 弹窗
│   │   ├── App.css              # 全局样式 + 弹窗样式
│   │   ├── components/
│   │   │   ├── SearchInput.jsx  # 搜索输入框 + 配置面板
│   │   │   ├── ProblemChain.jsx # React Flow 画布 + 窗口控制
│   │   │   ├── FlowNode.jsx     # 自定义节点卡片
│   │   │   ├── ChainNode.jsx    # 链节点组件
│   │   │   ├── BezierEdge.jsx   # 自定义贝塞尔连线
│   │   │   ├── DetailDrawer.jsx # 右侧详情抽屉
│   │   │   ├── ResearchReport.jsx # 最终研究报告 + 导出
│   │   │   └── TaskSidebar.jsx  # 任务侧边栏
│   │   ├── hooks/
│   │   │   └── useSSE.js        # SSE 实时连接 Hook
│   │   └── utils/
│   │       └── download.js      # 文件下载工具
│   ├── public/
│   │   └── favicon.svg          # 网站图标
│   ├── index.html
│   ├── vite.config.js
│   └── package.json
├── pic/
│   └── think_chain.png          # 运行时效果图
├── start.bat                    # Windows 一键启动脚本
├── DESIGN.md                    # 详细设计文档
└── README.md                    # 本文件
```

## 提示词维护

- 各 agent 的系统提示词统一放在 `backend/prompts/*.md`，代码中通过 `utils/prompt_loader.py::load_prompt('<name>')` 加载；
- 调整提示词只需修改对应 Markdown，重启服务后生效，无需改动 Python；
- `decomposer_system.md` 含 `{max_count}` 占位符，由代码调用 `.format(max_count=...)` 填充；
- 新增提示词：在 `backend/prompts/` 下新建 `<name>.md`，并在对应 agent 中调用 `load_prompt('<name>')`。

## 快速开始

### 前置要求

- Python 3.11+
- Node.js 18+
- LLM API Key（支持 OpenAI 兼容接口的模型网关）

### 1. 配置后端

```bash
cd backend

# 安装依赖
pip install -r requirements.txt

# 配置环境变量
cp .env.example .env
```

编辑 `.env` 文件，填入你的 API 配置：

```bash
# LLM 配置（以下为占位符，请替换为部署环境的实际值）
LLM_MODEL=__YOUR_MODEL_ID__
LLM_PROVIDER=__YOUR_LLM_PROVIDER__    # 模型网关协议标识（openjiuwen ProviderType 枚举值）
OPENAI_API_KEY=__YOUR_API_KEY__
OPENAI_BASE_URL=__YOUR_BASE_URL__     # 模型网关地址（必填）
KEYWORD_LLM_MODEL=                    # 可选，关键词提取专用模型（空则回退到 LLM_MODEL）
REPORT_LLM_MODEL=                     # 可选，报告生成专用模型（空则回退到 LLM_MODEL）
LLM_TEMPERATURE=0.3

# 搜索配置（可选，提供后优先使用 Tavily）
TAVILY_API_KEY=__YOUR_API_KEY__
TAVILY_USAGE_URL=                     # 可选：额度查询接口完整地址，留空则前端不展示额度

# 代理配置（中国大陆访问 DuckDuckGo 可能需要）
# HTTP_PROXY=http://127.0.0.1:7890
# HTTPS_PROXY=http://127.0.0.1:7890

# 研究控制参数
MAX_SEARCH_COUNT=50
MAX_CONCURRENT_SEARCHES=6        # 搜索并发数
MAX_CONCURRENT_ANALYSES=6        # 分析并发数

# 服务运行配置
HOST=0.0.0.0
PORT=8000
```

### 2. 配置前端

```bash
cd frontend

# 安装依赖
npm install
```

### 3. 启动服务

```bash
# 终端 1：启动后端
cd backend
python main.py
# 后端运行在 http://localhost:8000

# 终端 2：启动前端
cd frontend
npm run dev
# 前端运行在 http://localhost:5173
```

打开浏览器访问 `http://localhost:5173`，输入研究话题即可开始。

## 配置与安全

- 禁止提交任何真实 API Key；密钥只写入本地 `.env`，仓库仅保留 `.env.example` 占位模板
- `LLM_PROVIDER` 与 `OPENAI_BASE_URL` 均为必填项，未配置时启动调用会给出明确错误提示
- 代码中不内置任何厂商模型名、Provider 标识或服务地址默认值，均由部署方通过 `.env` 注入
- `TAVILY_USAGE_URL` 为可选配置；未配置时额度查询接口返回明确提示，不影响搜索功能
- 解析/搜索类外部调用应通过企业网关或已授权地址发起，避免向未授权第三方地址发送数据

## 使用说明

### 前端配置面板

点击搜索框下方的"高级配置"可展开配置面板，支持实时调整以下参数：

| 分组 | 配置项 | 说明 |
|------|--------|------|
| 基本参数 | 研究深度 / 迭代次数 / 子问题数 | 控制问题链的层级和广度 |
| 搜索参数 | 每查询结果数 / 搜索并发 / 最大搜索次数 | 控制搜索行为和总预算 |
| 模型与密钥 | LLM API Key / 模型 / Base URL / Temperature | LLM 调用配置，API Key 脱敏显示 |
| 搜索密钥 | Tavily API Key | Tavily 搜索配置，脱敏显示 |

修改后点击"保存到服务端"即可热更新到 `.env` 文件，无需重启服务。

### 导出报告

研究完成后，点击报告区域的"导出报告"按钮，可选择：
- Markdown (.md)
- Microsoft Word (.docx)
- PDF (.pdf)
- HTML (.html)

### 问题链交互

- **最大化/最小化**：问题链窗口支持展开全屏和收起
- **手动深入探索**：对于标记为"因迭代次数限制，该问题未被深入研究"的节点，可点击触发深入搜索
- **画布缩放**：可视化区右上角提供放大/缩小/适应视图按钮

## 效果预览

### 主页界面

![主页界面](pic/homePage.png)

### 问题链运行时效果

![问题链运行时效果](pic/think_chain.png)

## 架构

```
前端 (React + Vite + React Flow)         后端 (FastAPI + openjiuwen)
┌────────────────────────────┐        ┌──────────────────────────────┐
│  SearchInput               │  POST  │  /api/research/start         │
│  ├─ 配置面板 (热更新 .env)  │        │  openjiuwen PregelGraph 工作流:│
│  ProblemChain (React Flow) │ ─────► │  decompose → search → analyze│
│  ├─ FlowNode (自定义节点)   │        │  → gap_detect → compile      │
│  ├─ DetailDrawer (详情抽屉) │  SSE   │  /api/research/stream/{id}   │
│  └─ 缩放/全屏控制           │ ◄───── │                              │
│  ResearchReport            │  POST  │  /api/research/export        │
│  └─ 导出 (md/docx/pdf/html)│ ─────► │                              │
└────────────────────────────┘        └──────────────────────────────┘
```

### openjiuwen PregelGraph 工作流

```
START → decompose(拆解话题) → search(搜索) → analyze(分析)
          ↑                                      │
          │                      ┌───────────────┘
          │                      ▼
          │               gap_detect(缺口检测)
          │                 /          \
          │           有缺口          无缺口
          │              │              │
          └──────────────┘              ▼
          (生成子问题继续)    compile_report(生成报告) → END
```

## Agent + Skill 双模式

本项目同时提供两种 Agent 调用范式，可按场景选择：

| 模式 | 入口 | 特点 |
|------|------|------|
| **Workflow 模式** | `POST /api/research/start` | 固定 PregelGraph 工作流（decompose→search→analyze→gap_detect→report），可控、可复现，前端默认走此模式 |
| **ReAct 模式** | `POST /api/research/react/start` | LLM 自主决策调用 Skill，灵活、适合交互式问答 |

### Skill 加载

场景 `skills/` 目录只放 `*.ref.yaml`。启动时 `agent_store.py::init_agent_store()` 调用
`utils/skill_refs.py::resolve_ref_skills()` 解析 ref，定位
`community/finance/workshop/skills/question-chain-visualization/` 下的真源。
ReActAgent 构造时由 `react_research_agent.py::_load_skill_guides()` 原生读取各
`SKILL.md` 的「## 步骤」章节并静态注入 system prompt（不经 SDK 文件锁通道）。

5 个原子 Skill：

- `topic-decompose` — 拆解话题为递进子问题链
- `web-search` — 多引擎网页搜索
- `result-analyze` — 提炼结论并标注完善度
- `gap-detect` — 检测知识缺口并给出追问
- `report-generate` — 综合节点结论生成 Markdown 报告

### 核心文件

| 文件 | 职责 |
|------|------|
| `backend/agents/deep_research_agent.py` | `DeepResearchAgent(BaseAgent)` — Workflow 模式，封装 PregelGraph 工作流，提供 `invoke`（批量返回报告+问题链）和 `stream`（流式产出事件）两种调用方式 |
| `backend/agents/react_research_agent.py` | `create_react_agent()` — ReAct 模式，构造 ReActAgent 并注入 5 个 @tool 与 LLM 配置 |
| `backend/agent_store.py` | Agent 注册中心 — 在 FastAPI 启动时注册 DeepResearchAgent + ReActResearchAgent + 5 个 @tool + 场景 Skills 到 openjiuwen Runner 与 SkillManager |

### 调用方式

**Workflow 模式**：
- **invoke**: 传入话题字符串，返回 `{title, content, summary, nodes, metrics}`
- **stream**: 异步生成器，逐个 yield 研究过程中的 `{event_type, data}` 事件

**ReAct 模式**：
- 调用 `POST /api/research/react/start`，body 为 `{"topic": "..."}`
- 返回 `{"output": "<markdown 报告>", "result_type": "answer|error"}`

### 与 FastAPI 的关系

`main.py` 的 `lifespan` 中调用 `init_agent_store()` 注册 Agent 与 Skills。Agent Store 初始化失败不影响现有 REST API 功能（降级为警告日志）；ReAct 模式初始化失败也不影响 Workflow 模式。

## 技术栈

| 类别 | 技术 | 用途 |
|------|------|------|
| 后端框架 | FastAPI 0.115 | REST API + SSE |
| 工作流 | openjiuwen 0.1.16 | 研究流程编排 + Agent 框架 |
| LLM | openjiuwen Model | LLM 调用（兼容 OpenAI 接口） |
| 搜索 | Tavily / duckduckgo-search / Bing | 多引擎网页搜索 |
| 前端 | React 18 + Vite 5 | UI 框架 |
| 画布 | @xyflow/react 12 | 问题链可视化 |
| 布局 | dagre | 层次布局计算 |
| 通信 | SSE (EventSource) | 实时推送 |
| 导出 | python-docx / weasyprint / markdown | 报告导出 |

## 常见问题

### DuckDuckGo 搜索超时 / 失败

DuckDuckGo 在中国大陆可能无法直接访问，可尝试：

1. 配置代理（在 `.env` 中设置 `HTTP_PROXY` / `HTTPS_PROXY`）
2. 配置 `TAVILY_API_KEY`（Tavily 为付费服务，但搜索质量更好）

### Tavily API Key 无效或过期

系统会自动检测 Tavily Key 错误：
- 单次研究任务内连续出错 **5 次**后，前端会自动弹窗提醒
- 弹窗可选择"修改配置"（展开配置面板修改 Key）或"继续搜索"
- 选择"继续搜索"后，系统会自动禁用 Tavily，改用 DuckDuckGo / Bing 继续完成研究

### 前端配置保存失败 / .env 格式异常

- 确保 `backend/.env` 文件存在且后端有写入权限
- 配置保存时自动去重并修正换行，无需手动编辑

### 前端无响应

1. 确认后端终端有 `[RUN] 调用 research_graph.ainvoke...` 日志
2. 确认前端终端无报错，页面无 CORS 错误
3. 检查 `backend/logs/app_*.log` 查看详细日志

### 模型返回格式异常

部分模型网关的 structured output 可能返回 JSON 字符串而非对象，代码已通过 Pydantic `field_validator` 兼容处理。

## License

MIT
