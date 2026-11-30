# 面客智能体 Agent

| 中文名称 | 面客智能体 Agent           |
| ---- | --------------------- |
| 英文名称 | customer-facing-agent |

面向银行面客场景的 MOA 智能体工程集合：以社区 MOA 基座构建「L1 意图分发 → L2 理财购买」组网，并提供银行多智能体示例、公共父 POM 与 AG-UI 调试前端。基座源码只读，业务差异全部沉淀在本目录的配置、Skill 资产与启动脚本中。

## 基本功能

- L1 入口智能体：候选匹配 + 意图路由 + A2A 委派，`moa.skill-agent.enabled: false`
- L2 理财购买智能体：8 个 operation（A2A / SCRIPT）编排推荐、换一批、选品、余额、转账与购买
- 沙箱执行：SCRIPT 类 operation 经 jiuwenbox 执行 Python 脚本并调用 MCP
- 多轮会话与 HITL：选择卡、确认卡、`interrupt_start` 与 `task_completed` 事件透传
- 银行智能体示例：`bank-agents` 下工作流智能体、DeepAgent、MOA、AgentScope 独立子工程
- 调试前端：Node 内置模块实现的静态托管与 AG-UI ↔ L1 SSE 协议桥接
- 模型信息脱敏：密钥、网关地址、模型名只通过环境变量注入

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 银行面客智能体入口与组网样板（手机银行理财办理场景） |
| 触发方式 | HTTP custom-rest + SSE；前端 AG-UI；A2A 直连 L2 |
| 输入 | 用户自然语言（我要买理财 / 换一批 / 就买某产品 / 确认）、会话 ID、模型与下游服务配置 |
| 输出 | 流式回复、理财产品列表与选择卡、购买确认卡、办理回执 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| L1 智能体实现 | `l1-moa-agent/` | 候选包、意图路由、A2A 委派与 custom-rest 入口 |
| L2 智能体实现 | `l2-moa-agent-wealth-purchase/` | 本地 Skill 引擎、8 个 operation、沙箱脚本与下游 A2A |
| 公共父 POM/BOM | `framework/pom.xml` | 统一基座依赖版本、公共依赖与插件配置 |
| 银行智能体集合 | `bank-agents/` | 工作流、DeepAgent、MOA、AgentScope 等独立示例子工程 |
| 调试前端 | `fontend/` | AG-UI 静态页面与 `/v1/query` 协议桥接（Node ≥ 18） |
| 构建指南 | `docs/MOA-Agent构建指南.md` | 基座安装、配置契约、启动与端到端验收 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 当前未引用；L2 Skill 资产见 `l2-moa-agent-wealth-purchase/assets/skills/` |
| 本目录引用声明 | 暂无 `*.ref.yaml` | — |
| 验收 | `../testcase/` 或各子工程 README | 本次提交不含测试代码；按子工程 README 完成多轮 SSE 验收 |

## 目录结构

```
agent/
├── README.md
├── framework/                          # 公共父 POM/BOM（packaging=pom）
├── l1-moa-agent/                       # L1 入口：意图识别与分发
│   ├── assets/config/{remote-agents.yml,pack.yaml}
│   ├── shell/{start.ps1,.env.example}
│   └── src/main/...
├── l2-moa-agent-wealth-purchase/       # L2 理财购买：本地 Skill 引擎
│   ├── assets/{config,skills}/
│   ├── docs/
│   ├── mock/
│   ├── shell/
│   └── src/main/...
├── bank-agents/                        # 银行多智能体示例集合
│   ├── workflow-agent-finance-v1/
│   ├── deepagent-agent-risk-review/
│   ├── moa-agent-wealth-purchase/
│   ├── agentscope-hotel/
│   ├── bank-common/
│   └── frontend/
├── fontend/                            # AG-UI 调试前端与协议桥接
└── docs/                               # MOA-Agent 构建指南
```

## 快速开始

前置条件：JDK 17+、Maven 3.9.x、Node ≥ 18（前端）；L2 的 SCRIPT 类 operation 另需 Python 3.10+ 与 Docker + jiuwenbox（默认网关 `http://127.0.0.1:8321`）。

```bash
# 1) 安装社区 MOA 基座（在社区源码仓库根目录，只安装不改源码）
mvn -pl common/agents/moa-agent -am install -DskipTests

# 2) 安装公共父 POM（首次或修改公共依赖后）
mvn -f framework/pom.xml clean install -DskipTests
```

```powershell
# 3) 配置模型环境变量（密钥不写入配置文件）
Copy-Item .\l1-moa-agent\shell\.env.example .\l1-moa-agent\shell\.env.local.ps1
Copy-Item .\l2-moa-agent-wealth-purchase\shell\.env.example .\l2-moa-agent-wealth-purchase\shell\.env.local.ps1
# 填写 LLM_API_KEY / LLM_API_BASE / LLM_MODEL

# 4) 按「Mock / 沙箱 → L2 → L1」顺序启动
python .\l2-moa-agent-wealth-purchase\mock\mock_versatile_server.py
powershell -ExecutionPolicy Bypass -File .\l2-moa-agent-wealth-purchase\shell\start.ps1 -Port 18091
powershell -ExecutionPolicy Bypass -File .\l1-moa-agent\shell\start.ps1 -Port 18092
```

```bash
# 5) 启动调试前端（默认 http://127.0.0.1:18080，上游 L1 为 18092）
node fontend/server.js
```

完整步骤、配置契约与四轮验收明细见 [`docs/MOA-Agent构建指南.md`](./docs/MOA-Agent构建指南.md)。

## 配置与安全

- 禁止提交 API Key；仅使用 `shell/.env.example` 说明变量名，`.env.local.ps1` 已被 `.gitignore` 忽略
- 模型配置只保留 `${LLM_API_KEY}` / `${LLM_API_BASE}` / `${LLM_MODEL}` 占位符，未注入时启动即失败
- 社区 MOA 基座源码与配置只读，业务差异仅写入本工程 `application.yml`、`assets/` 与启动脚本
- 示例中的客户号、卡号、姓名等均为虚构演示数据，不接入真实业务数据
- 下游地址、沙箱网关与 MCP 凭据均通过环境变量注入，不落配置文件
