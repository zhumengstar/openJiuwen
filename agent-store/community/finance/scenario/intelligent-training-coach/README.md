# intelligent-training-coach — 智能陪练

| 中文名称 | 智能陪练                |
| ---- | ------------------- |
| 英文名称 | intelligent-training-coach |

面向保险/银行/券商一线销售人员的 AI 智能陪练平台，支持模拟对练、话术推荐、阶段点评、综合复盘等完整销售培训流程，覆盖约访、寒暄、事实发现、产服讲解、异议处理、成交等全链路场景。

## 基本功能

- **六阶段销售陪练**：约访 → 寒暄 → 事实发现 → 产服讲解 → 异议处理 → 成交，支持阶段回退
- **多模式编排**：考试（A1）、对练（A2）、顾问扮演（B）、实时推荐（C）四种陪练模式
- **AI 工作流引擎**：4 个 openJiuwen JSONL 工作流（考点生成、拟客对话、话术推荐、细化点评）
- **HNW 异议处理**：高净值客户 LSCPA 五步法与 7 类异议专项 Skill
- **Web 全栈平台**：Flask 后端 + 19 页面前端，含学习/考试/评估/管理模块
- **测试与评测**：7 模块 UT + 9 场景 E2E，配套自动化评测工具引用

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 保险/银行/券商一线销售、培训主管、私行客户经理 |
| 典型触发 | 新产品上线需话术演练、考核前模拟客户对练、访前复盘话术 |
| 金融子域 | 零售金融销售培训 / 私行 / 保险 |
| 输入 | 产品文档、客户画像、销售对话记录、陪练模式选择 |
| 输出 | 分阶段话术推荐、阶段/综合点评报告、考试成绩与改进建议 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | 4 个 Agent 工作流定义（JSONL）：考点生成、拟客对话、话术推荐、细化点评 |
| `dryrun/` | 有内容 | 试运行主包（Flask 后端 + 21 页面前端 + 业务数据），详见 [dryrun/README.md](dryrun/README.md) |
| `skills/` | 仅引用 | 5 个 workshop skill 引用文件（.ref.yaml） |
| `mcp/` | 空 | — |
| `tools/` | 仅引用 | 1 个 workshop tool 引用文件（`Automated-Evaluation-Tool.ref.yaml`） |
| `dataset/` | 有内容 | 数据集说明文档（README.md），含产品说明书示例说明 |
| `model/` | 有内容 | 模型说明文档（README.md），含 4 个工作流的 LLM 配置与参数策略 |
| `doc/` | 有内容 | 附件说明文档（README.md），含 DryRun 部署指导 |
| `testcase/` | 有内容 | UT 单元测试（7 模块）+ E2E 端到端测试（9 场景），详见 [testcase/README.md](testcase/README.md) |

## workshop 引用

- skill: `ai-coach-practice-master`、`ai-coach-script-recommend`、`ai-coach-hnw-objection`、`ai-coach-stage-evaluation`、`ai-coach-product-spec`
- mcp: 无
- tool: `Automated-Evaluation-Tool`

## 技术栈

| 层 | 技术 |
| ---- | ------ |
| 后端 | Python 3.11 + Flask + requests + cryptography（Fernet 加密） |
| 前端 | HTML5 + CSS3 + 原生 JavaScript（无框架），19 页面 |
| AI 引擎 | openJiuwen agent-studio（4 个工作流） |
| LLM 模型 | Qwen3-32B（拟客）、DeepSeek-V4-Flash（考点生成/话术推荐/点评） |
| 存储 | SQLite（加密配置）+ JSON 文件（业务数据） |

## 目录结构

```
intelligent-training-coach/
├── agent/                          # Agent 工作流定义
│   └── workflow/                   #   4 个 JSONL 工作流文件
├── dryrun/                         # 试运行主包（核心）
│   ├── web_app.py                  #   Flask 主应用（55+ 路由）
│   ├── call_api.py                 #   对话客户端（IAM 鉴权 + SSE）
│   ├── db_helper.py                #   加密配置数据库（SQLite + Fernet）
│   ├── api_config.json             #   多环境 API 地址配置
│   ├── customer_config.json        #   客户画像默认配置（3 个示例客户，已脱敏）
│   ├── API接口文档.md              #   API 接口文档（27 节）
│   ├── frontend/                   #   前端页面（19 HTML + 静态资源）
│   │   ├── learn/                  #     学习模块（7 页面）
│   │   ├── exam/                   #     考试模块（5 页面 + 推荐话术数据）
│   │   ├── evaluate/               #     评估模块（5 页面）
│   │   └── manage/                 #     管理模块（1 页面）
│   ├── diagrams/                   #   系统架构图（2 SVG + 索引页）
│   ├── docs/                       #   需求文档 + 前端设计文档
│   ├── history_chat/               #   聊天记录存储
│   ├── stage_feedback_result/      #   阶段点评结果
│   ├── evaluation_result/          #   综合点评结果
│   └── learn_knowledge/            #   学习知识库
├── skills/                         # workshop skill 引用（5 个 .ref.yaml）
├── tools/                          # workshop tool 引用（1 个 .ref.yaml）
├── dataset/                        # 数据集说明
├── model/                          # 模型说明
├── doc/                            # 附件说明
├── testcase/                       # 测试用例
│   ├── ut/                         #   单元测试（7 模块，无 LLM 无 HTTP）
│   ├── e2e/                        #   端到端测试（9 场景）
│   └── run_tests.py                #   测试运行器 + HTML 报告生成
└── README.md
```

## 如何运行

优先查看 [`dryrun/README.md`](dryrun/README.md)；本地或远端部署任选其一（见下方方式 1、方式 2），Agent 工作流部署参考 [DryRun部署指导.docx](doc/DryRun部署指导.docx)。

## 方式1: 本地部署DryRun

### 环境要求

- Python >= 3.11
- pip

### 1. 安装依赖

```bash
pip install flask requests cryptography
```

### 2. 配置 API 地址

编辑 `dryrun/api_config.json`，填入 Agent 工作流地址：

```json
{
  "active": "agent-studio",
  "environments": {
    "agent-studio": {
      "learn_api_url": "https://__YOUR_WORKSPACE_ID__/v1/agents/__YOUR_LEARN_AGENT_ID__/run",
      "exam_api_url": "https://__YOUR_WORKSPACE_ID__/v1/agents/__YOUR_EXAM_AGENT_ID__/run",
      "recommend_api_url": "https://__YOUR_WORKSPACE_ID__/v1/agents/__YOUR_RECOMMEND_AGENT_ID__/run",
      "stage_feedback_api_url": "https://__YOUR_WORKSPACE_ID__/v1/agents/__YOUR_FEEDBACK_AGENT_ID__/run"
    }
  }
}
```

> 也可通过前端「评估 > 模型配置」页面在线修改，配置持久化到 SQLite 加密数据库。

### 3. 启动服务

```bash
cd dryrun
python web_app.py
```

访问 http://127.0.0.1:5000/ 即可使用（任意用户名密码登录）。

## 方式2: 远端部署DryRun
部署方式请参考 [DryRun部署指导.docx](doc/DryRun部署指导.docx)的“3.远端部署DryRun”章节。

## Agent 工作流

项目依赖 4 个 Agent 工作流，定义在 `agent/workflow/` 目录：

| 工作流 | 功能 | 模型 | 流式 |
|--------|------|------|:----:|
| 考点生成 | 从产品文档提取学习要点和考点 | DeepSeek-V4-Flash | 否 |
| 拟客对话 | 模拟客户与坐席对话 | Qwen3-32B | 是 |
| 话术推荐 | 根据对话上下文推荐话术 | DeepSeek-V4-Flash | 是 |
| 细化点评 | 按阶段评估话术质量 | DeepSeek-V4-Flash | 否 |

工作流部署方式请参考 [DryRun部署指导.docx](doc/DryRun部署指导.docx)的“1.节Agent Workflow部署”章节。



## 测试

```bash
# UT 单元测试（无 LLM、无 HTTP 依赖）
pip install -r testcase/ut/requirements-dev.txt
pytest testcase/ut -v

# E2E 端到端测试（需先启动 dryrun 服务）
pip install -r testcase/e2e/requirements-dev.txt
pytest testcase/e2e -v

# 全部测试 + HTML 报告
python testcase/run_tests.py
```

详见 [testcase/README.md](testcase/README.md)。

## 架构图

系统提供 2 张架构 SVG，可通过浏览器查看：

| 图表 | 文件 | 说明 |
|------|------|------|
| 系统架构图 | `dryrun/diagrams/architecture.svg` | 整体架构、模块关系 |
| 流程图 | `dryrun/diagrams/flow_diagram.svg` | 业务流程 |

## 相关文档

| 文档 | 路径 | 说明 |
|------|------|------|
| DryRun 详细文档 | [dryrun/README.md](dryrun/README.md) | 启动、API、目录结构、数据存储 |
| API 接口文档 | [dryrun/API接口文档.md](dryrun/API接口文档.md) | 27 节完整接口说明 |
| 工作流文档 | [agent/workflow/README.md](agent/workflow/README.md) | 4 个工作流节点链路与参数 |
| 模型说明 | [model/README.md](model/README.md) | LLM 配置与参数策略 |
| 测试文档 | [testcase/README.md](testcase/README.md) | UT + E2E 用例清单与运行方式 |
