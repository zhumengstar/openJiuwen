# workflow-agent-finance-v1

基于 openjiuwen agent-runtime 的**多工作流金融智能体**。服务通过 A2A 协议对外暴露一个 WorkflowAgent，内部注册了
「转账 / 理财 / 余额查询」三个确定性工作流，由意图识别（Intent Detection）把用户请求路由到对应工作流，
缺失字段通过 `questioner` 节点多轮追问补齐，最终以 SSE 流式返回结果。

## 核心特性

- **A2A 协议**：JSON-RPC 2.0，方法 `SendStreamingMessage`，端点 `POST /a2a/`，`Accept: text/event-stream`
- **多工作流意图路由**：每次请求前置一次 LLM 意图识别，从 3 个工作流中选出最匹配的一个
- **中断 / 恢复（interrupt）**：信息不完整时返回 `TASK_STATE_INPUT_REQUIRED`，客户端带上 `taskId` 续传即可继续执行
- **模型可插拔**：通过环境变量注入 provider / api-key / api-base / model，代码无需改动

## 目录结构

```
workflow-agent-finance-v1/
├── pom.xml                     # 模块 POM（父 POM 位于 ../pom.xml）
├── README.md
├── src/main/java/com/openjiuwen/example/intentbank/workflow/
│   └── WorkflowAgentApplication.java   # 入口：装配 WorkflowAgent + 三个工作流
├── src/main/resources/
│   └── application.yml         # 端口、A2A 元信息、模型参数
├── shell/
│   ├── start.sh                # 启动脚本（Git Bash / Linux / macOS）
│   ├── start.ps1               # 启动脚本（Windows PowerShell）
│   ├── call-a2a.sh             # A2A 冒烟脚本（依次验证三个场景）
│   └── call-a2a.ps1            # A2A 冒烟脚本（Windows PowerShell）
├── logs/run/run.log            # 运行时日志
└── target/intent-bank-workflow-agent-runtime-0.1.1.jar   # 构建产物
```

父级 `bank-agents` 目录是 Maven 聚合工程，同时包含公共模块 `bank-common`（`bank-demo-common`）：

```
bank-agents/
├── pom.xml                     # 聚合 POM：bank-common + workflow-agent-finance-v1
├── bank-common/                # 公共模型配置（BankDemoProperties 等）
└── workflow-agent-finance-v1/  # 本模块
```

## 技术栈

| 组件 | 版本 / 说明 |
| --- | --- |
| JDK | 17+（`maven.compiler.release=17`，JDK 21 亦可运行） |
| Spring Boot | 4.0.7（`spring-boot-starter-webmvc`） |
| openjiuwen agent-runtime | `agent-runtime-java` 0.1.2（BOM import） |
| openjiuwen agent-core | `agent-core-java` 0.1.15 |
| 构建 | Maven 3.9.x |
| 传输 | HTTP + SSE（Server-Sent Events） |

## 工作流设计

| 工作流 ID | 名称 | 需补齐字段 | 完成文案 |
| --- | --- | --- | --- |
| `transfer_flow` | 转账服务 | `amount`：转账金额 | 转账服务完成，记录的转账金额为 `{{amount}}`。 |
| `invest_flow` | 理财服务 | `product`：理财产品名称 | 理财服务完成，选择的理财产品为 `{{product}}`。 |
| `balance_flow` | 余额查询 | `account`：账户号码 | 余额查询完成，登记的账户号码为 `{{account}}`，余额为 18000 元。 |

每个工作流的结构一致：

```
start ──> questioner ──> end
```

- `start`：把用户输入 `query` 透传下去
- `questioner`：由 LLM 从用户回复中抽取目标字段，抽不到就再次追问（最多 10 轮）
- `end`：用 `responseTemplate` 渲染最终答复

意图识别由 `WorkflowAgent` 控制器完成：把三个工作流的名称 + 描述交给模型选择。
若识别失败（例如模型调用超时），框架会**回退到第一个工作流**（本项目中即 `transfer_flow`）。

## 配置

### 环境变量

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `LLM_PROVIDER` | `__YOUR_LLM_PROVIDER__` | 模型供应商（需通过环境变量覆盖） |
| `LLM_API_KEY` | 无（必填） | 模型 API Key，缺失时启动失败 |
| `LLM_API_BASE` | `__YOUR_BASE_URL__` | 模型服务兼容端点（需通过环境变量覆盖） |
| `LLM_MODEL` | 空（必填） | 模型名称 |
| `LLM_SSL_VERIFY` | `true` | 是否校验 HTTPS 证书 |
| `WORKFLOW_AGENT_PORT` / `PORT` | `18205` | 服务端口 |

### application.yml

```yaml
server:
  port: ${WORKFLOW_AGENT_PORT:18205}

spring:
  application:
    name: workflow-agent
  config:
    import: optional:file:./application-intent_local.yml   # 可选本地覆盖配置

openjiuwen:
  service:
    agent-id: workflow-agent
    handler: agentcore
    a2a:
      agent-name: WorkflowAgent
      agent-description: 多工作流金融助手：转账、理财、余额查询
      streaming: true

bank:
  demo:
    llm:
      provider: ${LLM_PROVIDER:__YOUR_LLM_PROVIDER__}
      api-key: ${LLM_API_KEY:}
      api-base: ${LLM_API_BASE:__YOUR_BASE_URL__}
      model-name: ${LLM_MODEL:}
      temperature: 0.0
      top-p: 0.8
      timeout: 120s             # 单次 LLM 调用超时（意图识别也受此约束）
      completion-timeout: 600s
```

> 参数绑定类：`bank-common` 中的 `BankDemoProperties`（`@ConfigurationProperties("bank.demo")`）。

## 构建与启动

### 1. 构建

在 `bank-agents` 目录（含聚合 POM）执行：

```bash
mvn -f bank-agents/pom.xml clean package -DskipTests
```

产物：`workflow-agent-finance-v1/target/intent-bank-workflow-agent-runtime-0.1.1.jar`

### 2. 启动

Windows 推荐使用 **Git Bash**（`C:\Windows\System32\bash.exe` 是 WSL，缺少 `/bin/bash`，无法直接运行本脚本）：

```bash
# Linux / macOS / Git Bash
export LLM_PROVIDER=__YOUR_LLM_PROVIDER__
export LLM_API_KEY=__YOUR_API_KEY__
export LLM_API_BASE=__YOUR_BASE_URL__
export LLM_MODEL=__YOUR_MODEL_ID__
./shell/start.sh                    # 先构建再启动
SKIP_BUILD=true ./shell/start.sh    # 跳过构建，直接启动已有 jar
PORT=18206 ./shell/start.sh         # 指定端口
```

```powershell
# Windows PowerShell
$env:LLM_PROVIDER = "__YOUR_LLM_PROVIDER__"
$env:LLM_API_KEY  = "__YOUR_API_KEY__"
$env:LLM_API_BASE = "__YOUR_BASE_URL__"
$env:LLM_MODEL    = "__YOUR_MODEL_ID__"
.\shell\start.ps1                   # 先构建再启动
.\shell\start.ps1 -SkipBuild -Port 18205
```

启动成功日志（`logs/run/run.log`）：

```
Tomcat started on port 18205 (http) with context path '/'
Started WorkflowAgentApplication in 6.009 seconds
```

## 调用方式

`POST /a2a/`，请求体为 JSON-RPC 2.0，响应为 SSE（每行 `data: {...}`）。

### 第一轮：发起请求

```bash
curl -s -N -X POST http://127.0.0.1:18205/a2a/ \
  -H "Content-Type: application/json" \
  -H "Accept: text/event-stream" \
  -d '{"jsonrpc":"2.0","id":"1","method":"SendStreamingMessage","params":{"message":{"role":"ROLE_USER","contextId":"demo-1","parts":[{"text":"给客户1转账"}]}}}'
```

关键响应事件：

```json
data:{"jsonrpc":"2.0","id":"1","result":{"statusUpdate":{"taskId":"<task-id>","status":{"state":"TASK_STATE_INPUT_REQUIRED","message":{"parts":[{"text":"请补充转账金额，必须是数字或带货币单位的金额描述。"}]}}}}}
```

### 第二轮：带上 taskId 续传

```bash
curl -s -N -X POST http://127.0.0.1:18205/a2a/ \
  -H "Content-Type: application/json" \
  -H "Accept: text/event-stream" \
  -d '{"jsonrpc":"2.0","id":"2","method":"SendStreamingMessage","params":{"message":{"role":"ROLE_USER","contextId":"demo-1","taskId":"<task-id>","parts":[{"text":"100元"}]}}}'
```

任务状态流转：

```
TASK_STATE_SUBMITTED -> TASK_STATE_WORKING -> TASK_STATE_INPUT_REQUIRED
                                    ^                    |
                                    └── 带 taskId 续传 ──┘
                                                         |
                                                  TASK_STATE_COMPLETED
```

### 冒烟脚本

```bash
./shell/call-a2a.sh                                  # 默认 http://127.0.0.1:18205
./shell/call-a2a.sh http://127.0.0.1:18206           # 指定地址
```

```powershell
.\shell\call-a2a.ps1 -BaseUrl http://127.0.0.1:18205
```

脚本依次跑三个场景：转账（`给客户1转账` + `100元`）、理财（`我想买理财产品` + 理财产品名）、
余额（`帮我查一下余额` + 账号），校验每轮状态是否为预期的 `INPUT_REQUIRED` / `COMPLETED`，
任意场景失败即以非 0 退出。

## 日志与排障

- 日志文件：`logs/run/run.log`（同时输出到控制台）
- `GET /a2a/` 返回 **405** 属于正常现象（该端点只接受 POST）

常见问题：

| 现象 | 原因与处理 |
| --- | --- |
| 启动报 `请先设置环境变量 LLM_API_KEY` | 未设置 API Key，或使用了脱敏后的脚本未注入环境变量 |
| `端口 18205 已被占用` | 已有实例在运行，先停止或改用 `PORT=其他端口` |
| `Intent detection failed: timeout, using first workflow` | 意图识别 LLM 调用超时（默认 120s），框架回退到第一个工作流（转账）。表现为"理财/余额"请求被当成转账处理。可重试，或调大 `bank.demo.llm.timeout` / 更换更稳定的模型 |
| SSE 长时间无输出 | 每个请求都会先做一次意图识别 LLM 调用，工作流内的 `questioner` 还会再调用一次；网关较慢时首包会明显延迟 |
| Windows 下 `bash start.sh` 报 `execvpe(/bin/bash) failed` | 用了 WSL 的 bash，改用 Git Bash（如 `D:\Program Files\Git\bin\bash.exe`） |
