# 深度研究 — 问题链可视化系统设计文档

## 一、项目概述

本项目是一个类似 **A公司深度研究** 的交互式问题链可视化系统。用户输入研究话题后，系统自动拆解为递进式子问题链，逐层搜索、分析、识别知识缺口，最终生成完整的研究报告。整个过程通过**React Flow**画布实时可视化，节点间以贝塞尔曲线连接，支持点击节点查看详情。

### 核心特性

| 特性 | 说明 |
|------|------|
| 智能拆解 | LLM 将话题拆解为 3-4 层递进子问题 |
| 实时搜索 | 支持 Tavily / DuckDuckGo / Bing 多引擎搜索 |
| 动态分析 | 每层节点搜索后自动分析结论，标记知识缺口 |
| 可视化画布 | React Flow 渲染树形问题链，dagre 层次布局，贝塞尔曲线连线 |
| 节点展开 | 点击节点主体展开/收起结论摘要，展开后自动重新布局 |
| 详情抽屉 | 点击节点右上角图标弹出右侧详情面板，底部支持父/子节点导航 |
| 画布同步 | 切换详情节点时画布自动定位并高亮对应节点 |
| Tavily 额度 | 搜索配置面板实时显示 Tavily 已使用/总额度 |
| 实时推送 | SSE 实时推送节点状态变更到前端 |

---

## 二、系统架构

```
┌─────────────────────────────────────────────────────────────────┐
│                         前端 (React + Vite)                      │
│  ┌──────────────┐  ┌──────────────┐  ┌──────────────────────┐  │
│  │ SearchInput  │  │ ProblemChain │  │   ResearchReport     │  │
│  │   搜索输入    │  │  React Flow  │  │     研究报告          │  │
│  └──────────────┘  │   画布       │  └──────────────────────┘  │
│                    │ ┌──────────┐ │                             │
│                    │ │ FlowNode │ │                             │
│                    │ │ 自定义节点│ │                             │
│                    │ └──────────┘ │                             │
│                    │ ┌──────────┐ │                             │
│                    │ │DetailDrawer│                             │
│                    │ │ 详情抽屉  │ │                             │
│                    │ └──────────┘ │                             │
│                    └──────────────┘                             │
│                              ▲                                  │
│                              │ SSE (EventSource)                │
└──────────────────────────────┼──────────────────────────────────┘
                               │
┌──────────────────────────────┼──────────────────────────────────┐
│                         后端 (FastAPI)                           │
│                    ┌─────────┴─────────┐                        │
│                    │   /api/research/*  │                        │
│                    └─────────┬─────────┘                        │
│                              ▼                                  │
│                    ┌─────────────────────┐                      │
│                    │  openjiuwen Pregel  │                      │
│                    │       Graph         │                      │
│                    └─────────┬───────────┘                      │
│           ┌──────────────────┼──────────────────┐               │
│           ▼                  ▼                  ▼               │
│    ┌────────────┐   ┌────────────┐   ┌────────────┐            │
│    │ Decomposer │   │  Searcher  │   │  Analyzer  │            │
│    │  问题拆解   │   │  网页搜索   │   │  结果分析   │            │
│    └────────────┘   └────────────┘   └────────────┘            │
│                                              ▼                  │
│                                       ┌────────────┐           │
│                                       │ GapDetector│           │
│                                       │ 知识缺口检测│           │
│                                       └────────────┘           │
└─────────────────────────────────────────────────────────────────┘
```

---

## 三、后端设计

### 3.1 openjiuwen PregelGraph 工作流

```
START ──► decompose ──► search ──► analyze ──► gap_detect
                                    │              │
                                    │              ▼
                                    │         has_gaps?
                                    │         /        \
                                    │       yes        no
                                    │        │          │
                                    └────────┘          ▼
                                    (循环搜索)      compile_report ──► END
```

| 节点 | 职责 | 输出 |
|------|------|------|
| `decompose` | LLM 拆解话题为递进子问题 | 根节点 + 初始子问题链 |
| `search` | 多引擎搜索每个子问题 | 来源列表 |
| `analyze` | LLM 分析搜索结果，判断结论是否明确 | 结论 + 知识缺口标记 |
| `gap_detect` | 基于缺口生成深层后续问题 | 子问题链 |
| `compile_report` | 汇总所有节点生成报告 | 统计报告 |

### 3.2 状态定义 (ResearchState)

```python
class ResearchState(TypedDict):
    topic: str                    # 研究话题
    max_depth: int                # 最大深度
    nodes: list[ChainNode]        # 所有节点
    pending_nodes: list[str]      # 待处理节点ID
    processed_count: int          # 已处理计数
    _emit: Optional[Callable]     # SSE 回调（状态内传递）
```

### 3.3 Agent 设计

#### Decomposer（问题拆解）
- **输入**: 研究话题
- **输出**: `DecomposeResult`（3-4 个递进子问题）
- **技术**: `openjiuwen call_llm_structured(messages, DecomposeResult)`（function calling + JSON 回退解析）
- **Prompt 策略**: 系统角色为"研究问题拆解专家"，要求由浅入深排列

#### Searcher（搜索执行）
- **策略链**（优先级从高到低）:
  1. **Tavily**（如果配置了 `TAVILY_API_KEY`）
  2. DuckDuckGo（`duckduckgo-search` AsyncDDGS `atext()`）
  3. 直接 HTTP 请求 DuckDuckGo HTML 页面
  4. Bing 搜索（国内可访问）
- **代理支持**: 自动读取 `HTTP_PROXY` / `HTTPS_PROXY` 环境变量
- **请求头**: 模拟 Chrome 120 真实浏览器

#### Analyzer（结果分析）
- **输入**: 子问题 + 搜索结果
- **输出**: `AnalysisResult`（结论 / 是否明确 / 缺口描述）
- **降级策略**: 搜索结果为空时，LLM 基于自身知识回答

#### GapDetector（缺口检测）
- **输入**: 分析结论
- **输出**: `GapDetectResult`（是否有缺口 + 后续问题列表）
- **字段校验**: Pydantic `field_validator` 兼容 B公司大模型返回 JSON 字符串的情况

### 3.4 数据模型

```python
class ChainNode(BaseModel):
    id: str
    question: str
    parent_id: Optional[str] = None   # 父节点ID（根节点为None）
    depth: int = 0                     # 层级（根节点=-1）
    status: NodeStatus                 # pending/searching/analyzing/completed/inconclusive
    conclusion: str = ''
    sources: list[Source] = []
    knowledge_gap: bool = False
    gap_description: str = ''
    is_root: bool = False              # 是否为根节点
    edge_label: str = ''               # 连线标签（关系关键词，如"技术发展"、"市场规模"）
    is_end: bool = False               # 是否为结束节点（研究完成）
```

---

## 四、前端设计

### 4.1 组件结构

```
App
├── SearchInput          # 搜索输入框
├── ProblemChain         # React Flow 画布容器
│   ├── ReactFlow        # 画布核心
│   │   ├── FlowNode     # 自定义节点（状态色 + 详情按钮）
│   │   ├── Background   # 网格背景
│   │   ├── Controls     # 缩放/平移控件
│   │   └── MiniMap      # 缩略图
│   └── DetailDrawer     # 右侧详情抽屉
└── ResearchReport       # 最终研究报告
```

### 4.2 节点设计 (FlowNode)

| 元素 | 说明 |
|------|------|
| 状态色块 | 左上角小圆点 + 状态文字 |
| 详情按钮 | 右上角文档图标，点击触发 `onOpenDetail` |
| 标题区 | 问题文本 |
| 状态颜色 | 绿色=completed / 橙色=inconclusive / 蓝色=searching / 灰色=pending |

**根节点特殊样式**:
- 宽度 400px（普通节点 300px）
- 紫色顶部边框（`#4f46e5`）
- 居中显示，无详情按钮
- 标签为"研究话题"

### 4.3 连线设计

- **类型**: `smoothstep`（React Flow 内置贝塞尔曲线）
- **颜色**: 根据子节点状态变化
  - completed → 绿色实线
  - inconclusive → 橙色实线
  - pending → 灰色虚线（`strokeDasharray: 5,5`）
- **动画**: searching / analyzing 状态下连线有动画

### 4.4 布局算法

树形递归布局，核心逻辑：

1. 根节点（`is_root=true`）固定在顶部中央 `(0, 0)`
2. 每个节点的子节点均匀分布在父节点下方
3. 子树宽度递归计算：`max(NODE_WIDTH + GAP, 子节点宽度之和)`
4. 层间距 180px，节点间距 40px

### 4.5 详情抽屉 (DetailDrawer)

- **触发**: 点击节点右上角文档图标
- **动画**: 右侧滑入（`translateX(100%) → 0`），背景遮罩淡入
- **内容分区**:
  - 头部：状态色块 + 关闭按钮
  - 问题标题
  - 结论区
  - 知识缺口区（黄色高亮）
  - 信息来源列表（标题 + 链接 + 摘要）

---

## 五、实时通信 (SSE)

### 事件类型

| event_type | data 字段 | 触发时机 |
|-----------|----------|---------|
| `node_update` | 完整 ChainNode 对象 | 节点状态变更时 |
| `progress` | `message`, `stage` | 阶段进度更新 |
| `report` | 统计报告 | 研究完成时 |
| `connected` | `session` | SSE 连接建立 |
| `error` | `message` | 异常发生时 |

### 解决的关键问题

**架构**: 采用 shared_state 闭包模式。所有 Executable 节点共享一个 dict，`_emit` 回调通过构造函数传入。PregelGraph 的 ConditionalRouter 无法访问 state，因此 router 也通过闭包捕获 shared_state。每个节点从 shared_state 中取出 `_emit` 回调，实现 SSE 事件推送。

---

## 六、配置说明

### 环境变量 (.env)

```bash
# === LLM 模型配置 ===
LLM_MODEL=__YOUR_MODEL_ID__
KEYWORD_LLM_MODEL=               # 可选，关键词提取专用模型（空则回退到 LLM_MODEL）
REPORT_LLM_MODEL=                # 可选，报告生成专用模型（空则回退到 LLM_MODEL）
LLM_TEMPERATURE=0.3

# === LLM 连接与密钥 ===
LLM_PROVIDER=__YOUR_LLM_PROVIDER__    # 模型网关协议标识（openjiuwen ProviderType 枚举值）
OPENAI_API_KEY=__YOUR_API_KEY__
OPENAI_BASE_URL=__YOUR_BASE_URL__    # 模型网关地址（必填）

# === 研究策略参数 ===
MAX_DEPTH=3
MAX_SUB_QUESTIONS=4
MAX_ITERATIONS=10
MAX_GAP_NODES=4
MAX_SEARCH_COUNT=50

# === 搜索策略参数 ===
SEARCH_RESULTS_PER_QUERY=8
MAX_CONCURRENT_SEARCHES=6
MAX_CONCURRENT_ANALYSES=6

# === 搜索 API 密钥 ===
TAVILY_API_KEY=__YOUR_API_KEY__
TAVILY_USAGE_URL=    # 可选：Tavily 额度查询接口完整地址，留空则前端不展示额度

# === 服务运行配置 ===
HOST=0.0.0.0
PORT=8000
```

配置项按 6 大分类组织，修改后通过前端配置面板保存时自动按分类重建 `.env` 文件。

---

## 七、技术栈

### 后端

| 技术 | 版本 | 用途 |
|------|------|------|
| FastAPI | 0.115.0 | Web 框架 |
| openjiuwen | 0.1.16 | 工作流编排 + Agent 框架 + LLM 调用 |
| duckduckgo-search | 6.3.3 | DuckDuckGo 搜索 |
| Tavily Python | 0.5.0 | AI 搜索引擎 |
| httpx | 0.28.1+ | HTTP 客户端 |
| sse-starlette | 2.1.3 | SSE 推送 |

### 前端

| 技术 | 版本 | 用途 |
|------|------|------|
| React | 18 | UI 框架 |
| Vite | 5 | 构建工具 |
| @xyflow/react | 12 | React Flow 画布 |
| EventSource | 原生 | SSE 接收 |

---

## 八、项目结构

```
question_chain_visualization/
├── backend/
│   ├── main.py                 # FastAPI 入口 + SSE 端点
│   ├── research_graph.py       # openjiuwen PregelGraph 核心
│   ├── agent_store.py          # Agent Store 注册中心
│   ├── config.py               # 环境配置（分类管理）
│   ├── database.py             # 任务数据库
│   ├── .env                    # 环境变量
│   ├── agents/
│   │   ├── decomposer.py       # 问题拆解 Agent
│   │   ├── searcher.py         # 多引擎搜索 Agent
│   │   ├── analyzer.py         # 结果分析 Agent
│   │   ├── gap_detector.py     # 知识缺口检测 Agent
│   │   ├── report_generator.py # 研究报告生成 Agent
│   │   └── deep_research_agent.py # DeepResearchAgent 封装
│   ├── models/
│   │   └── schemas.py          # Pydantic 数据模型
│   └── utils/
│       ├── openjiuwen_llm.py   # openjiuwen LLM 调用封装
│       ├── event_emitter.py    # SSE 事件管理
│       ├── exporters.py        # 报告导出
│       ├── scorer.py           # 搜索结果评分
│       └── token_estimator.py  # Token 估算
├── frontend/
│   ├── src/
│   │   ├── App.jsx             # 主应用 + SSE 处理
│   │   ├── App.css             # 全局样式
│   │   ├── components/
│   │   │   ├── SearchInput.jsx     # 搜索输入框
│   │   │   ├── ProblemChain.jsx    # React Flow 画布
│   │   │   ├── FlowNode.jsx        # 自定义节点
│   │   │   ├── ChainNode.jsx       # 链节点组件
│   │   │   ├── DetailDrawer.jsx    # 右侧详情抽屉
│   │   │   ├── ResearchReport.jsx  # 最终报告
│   │   │   └── TaskSidebar.jsx     # 任务侧边栏
│   │   ├── hooks/
│   │   │   └── useSSE.js           # SSE Hook
│   │   └── utils/
│   │       └── download.js         # 文件下载
│   └── package.json
└── DESIGN.md                   # 本设计文档
```

---

## 九、启动方式

```bash
# 1. 后端
cd backend
cp .env.example .env    # 编辑填入 API Key
pip install -r requirements.txt
python main.py           # http://localhost:8000

# 2. 前端
cd frontend
npm install
npm run dev              # http://localhost:5173
```

---

## 十、Agent 封装与 Agent Store

### 10.1 设计目标

将 PregelGraph 深度研究工作流封装为 openjiuwen 标准 Agent，通过 Agent Store 统一注册，支持被其他 Agent 调用或独立运行。

### 10.2 DeepResearchAgent

继承 `openjiuwen.core.single_agent.BaseAgent`，实现三个核心方法：

| 方法 | 说明 |
|------|------|
| `invoke(inputs, session)` | 批量执行完整研究流程，返回 `{title, content, summary, nodes, metrics}` |
| `stream(inputs, session)` | 异步生成器，通过 `asyncio.Queue` 桥接 `_emit` 回调，逐个 yield 研究事件 |
| `configure(config_dict)` | 覆盖 config.py 默认参数 |

### 10.3 Agent Store 注册

`agent_store.py` 在 FastAPI lifespan 中调用 `init_agent_store()`：

1. 启动 openjiuwen `Runner`
2. 注册 `DeepResearchAgent`（通过工厂函数 `lambda card: DeepResearchAgent(card)`）
3. 注册 5 个 `@tool`：`decompose_topic`、`search_web`、`analyze_results`、`detect_gaps`、`generate_report`

### 10.4 降级策略

Agent Store 初始化失败时，`main.py` lifespan 捕获异常并记录警告日志，不影响现有 REST API 和 SSE 功能。
