# 三个 DeepAgent 共用一个 Runtime

三个原生 DeepAgent 分别包装为 `JiuwenCoreAgentExtHandler`，用 `HostedAgentDefinitions.builder().add(id, handler)` 注册，运行在同一个 Spring Boot 应用中。

| 注册 ID | Core AgentCard.id | 功能 |
|---|---|---|
| deepagent-workflow | agent-a-deepagent | 保留 DeepAgent→DeepAgent 示例的 Agent A，调用原 DeepAgent Agent B |
| data-assistant | demo-data-core | 分析用户提供的数据，回答以 DATA_ANALYSIS 开头 |
| banking-assistant（默认） | agentcore-ext-deep-agent | 复制 remote-a2a-tool-demo 的 Agent A，调用 Versatile Agent B，再转发到业务 HTTP 服务 |

注册 ID 用于 Runtime 路由和存储作用域；Core ID 用于 Core 内部 Agent 状态。两者不要求相同。A2A Card 的名称用于展示，不覆盖注册 ID。三个 Agent 分别使用 `target/workspaces/<Core ID>`。

远端 Agent 在 `openjiuwen.service.a2a.agents.<注册 ID>.remote-agents` 下分别配置：`deepagent-workflow` 安装 `agent-b`，`banking-assistant` 安装 `versatile-agent`，数据 Agent 不配置远端工具。本例不配置全局远端，因此不再需要额外的工具过滤 Rail。

如配置全局 `openjiuwen.service.a2a.remote-agents`，全部实例都会继承。实例配置使用相同结构（`name`、`url`、`timeout-seconds`、`streaming`、`tls`）；不同名称追加，同名整条覆盖，不逐字段合并。未配置或空列表都继承全局，不表示禁用；局部同名目标发现失败时不会回退到全局目标。工具安装、启用后的 Intent 候选与实际调用使用同一份合并目录。这是配置作用域，不代替服务端鉴权；同进程目标可使用 `http://127.0.0.1:18192/a2a/agents/data-assistant` 这样的发现基址，Runtime 追加 `/.well-known/agent-card.json` 获取 Card，调用仍通过 HTTP A2A。

三个实例的所有入口共用 **18192** 端口，REST 与 A2A 不另起端口。两个原版示例保留各自源码和目录，端口安排如下：

| 应用 | 端口 | 来源 |
|---|---|---|
| 银行业务原 Agent A | 18190 | `agentcore-ext-remote-a2a-tool-demo/agent-a-deepagent-runtime` |
| Versatile Agent B | 18191 | `agentcore-ext-remote-a2a-tool-demo/agent-b-versatile-runtime` |
| 三实例 Runtime | 18192 | 本例 |
| DeepAgent Agent B | 18194 | `agentcore-ext-deepagent-remote-a2a-demo/agent-b-deepagent-runtime` |
| DeepAgent 原 Agent A（对照） | 18195 | `agentcore-ext-deepagent-remote-a2a-demo/agent-a-deepagent-runtime` |

## 构建

先按 Core、Runtime、Core Ext、Runtime Ext 的顺序安装匹配版本到同一个本地 Maven 仓库。本例使用 Core 0.1.16、Runtime 0.1.3，并需要包含实例级远端配置支持的 Runtime 与 Runtime Ext 制品；仅下载同版本旧制品不能代替该步骤。

在 `D:\Code\openJiuwen\agent-solution` 执行：

```powershell
mvn '-Dmaven.repo.local=D:/Code/openJiuwen/agent-solution/.m2/repository' -f common/agent-runtime-ext-java/pom.xml -pl agent-service-adapters/agent-service-adapters-agentcore-ext -am install
mvn '-Dmaven.repo.local=D:/Code/openJiuwen/agent-solution/.m2/repository' -f common/example/agentcore-ext-multi-agent-runtime/pom.xml package
mvn '-Dmaven.repo.local=D:/Code/openJiuwen/agent-solution/.m2/repository' -f common/agent-runtime-ext-java/pom.xml -pl agent-service-adapters/agent-service-adapters-versatile -am install
mvn '-Dmaven.repo.local=D:/Code/openJiuwen/agent-solution/.m2/repository' -f common/example/agentcore-ext-remote-a2a-tool-demo/pom.xml package
mvn '-Dmaven.repo.local=D:/Code/openJiuwen/agent-solution/.m2/repository' -f common/example/agentcore-ext-deepagent-remote-a2a-demo/pom.xml package
```

## 启动

本例和两个 Agent B 的 JAR 已打包时，在 PowerShell 中执行 `& .\start-demo.ps1`，默认启动两个 B 和本例，共三个 Java 进程。两个原 Agent A 仅用于对照：需要时先打包其 JAR，再执行 `& .\start-demo.ps1 -Only agent-a,deepagent-a`。也可用 `-Only agent-b,deepagent-b,agent-a,deepagent-a,multi-agent` 一次启动全部五个应用。

脚本优先读取当前环境的 `DEEPSEEK_API_KEY`，未设置时提示隐藏输入，不将密钥写入文件或 Java 命令行。启动前检查选定的 JAR 和端口，按顺序等待各应用 Card 就绪；日志保存在 `target/service-runs/<时间>`，终端打印各进程 PID。后续启动失败时已启动的应用会保留，便于排查。Card 就绪不等于真实模型验收通过。

启动、停止和重启统一使用 `start-demo.ps1`，通过 `-Only` 选择应用：

```powershell
# 默认 Start：启动本例和两个 B
.\start-demo.ps1

# 只重启本例，两个 B 保持运行
.\start-demo.ps1 -Action Restart -Only multi-agent

# 修改代码后，先停止、打包，再启动
.\start-demo.ps1 -Action Stop -Only multi-agent
mvn '-Dmaven.repo.local=D:/Code/openJiuwen/agent-solution/.m2/repository' -f pom.xml package
.\start-demo.ps1 -Only multi-agent

# 只检查重启条件，不停止或启动进程，也不读取密钥
.\start-demo.ps1 -Action Restart -Only multi-agent -CheckOnly
```

`Stop` 不要求 JAR 文件或模型密钥，未运行的应用会跳过。停止前统一校验选定端口上的 Java 进程及 `-jar` 参数，发现其他进程则拒绝操作；多个应用按启动顺序的逆序停止。`Restart` 会先检查 JAR、Java 和密钥，再停止选定应用并复用启动流程，不复制或替换 JAR。停止使用 Windows 进程终止机制，内存会话会丢失，不等同于应用优雅关闭。

使用真实模型，将 `DEEPSEEK_API_KEY` 注入启动进程环境；不在文件中保存密钥。可选环境变量：`DEEPSEEK_BASE_URL`（默认 `https://api.deepseek.com`）、`DEEPSEEK_MODEL`（默认 `deepseek-chat`）、`MULTI_AGENT_PORT`、`MULTI_AGENT_PUBLIC_URL`、`MULTI_AGENT_WORKSPACE`。

1. 两个远端 B 分别按 [DeepAgent 三轮示例](../agentcore-ext-deepagent-remote-a2a-demo/README.md) 和 [Versatile 业务示例](../agentcore-ext-remote-a2a-tool-demo/README.md) 启动。端口使用上表。Versatile B 的业务地址通过 `VERSATILE_URL` 配置，默认 `http://127.0.0.1:31113/v1/0/agents/main_planner/conversations/{conversation_id}`，该服务需已就绪。
2. 另开终端，在本示例目录执行：

```powershell
java -Dfile.encoding=UTF-8 -jar target/agentcore-ext-multi-agent-runtime-0.1.2.jar
```

`REMOTE_A2A_CARD_URL` 默认为 `http://127.0.0.1:18191`。更改服务端口时，同时设置匹配的 `MULTI_AGENT_PUBLIC_URL`，确保 Card 中声明的外部地址正确。

`DEEPAGENT_B_CARD_URL` 默认为 `http://127.0.0.1:18194`。`DEEP_AGENT_SKILLS_DIR` 指向原 Versatile 示例的 `skills` 目录。默认实例是 `banking-assistant`；如需将 DeepAgent 三轮工作流设为默认，可在启动时设置 `HOSTED_DEFAULT_AGENT=deepagent-workflow`。

## REST

`POST http://127.0.0.1:18192/v1/query`，`Content-Type: application/json`：

```json
{
  "agent_id": "data-assistant",
  "conversation_id": "data-example-1",
  "message": "计算这三个月销售额 10、20、30 的总额和平均值。",
  "stream": false
}
```

银行工作流使用 `agent_id: banking-assistant`。`agent_id` 缺省或为 null 时使用启动时选定的默认实例。`stream: true` 返回 SSE；`/v1/query/reactive`、启用的 `/query` 同样使用 body 中的字段。URL query 参数不覆盖 body。

## A2A 与 Card

| 功能 | 路径 |
|---|---|
| 默认 A2A | `/a2a` |
| 指定实例 A2A | `/a2a/agents/{注册 ID}` |
| 默认 Card | `/.well-known/agent-card.json` |
| 指定实例 Card | `/a2a/agents/{注册 ID}/.well-known/agent-card.json` |
| 实例清单 | `/a2a/agents` |

例如 `POST /a2a/agents/data-assistant`：

```json
{
  "jsonrpc": "2.0",
  "id": "request-1",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "contextId": "data-a2a-1",
      "parts": [{"text": "计算 10、20、30 的总额和平均值。"}]
    }
  }
}
```

SSE 使用 `SendStreamingMessage`。任务查询和订阅也必须发送到原目标的入口：`GetTask`、`SubscribeToTask`。

## 原 A → B 三轮工作流

使用 `/a2a/agents/deepagent-workflow`；REST 使用 body 中的 `agent_id: deepagent-workflow`。只有启动时将此实例设为默认，才能省略实例选择。每次三轮使用同一个 `contextId`，第二、三轮还需在 `params.message.taskId` 中传首轮返回的 Task ID，并保持原入口；不同验证旅程使用不同的 `contextId`。`contextId` 关联会话，不代替 A2A Task 标识。

1. `Start the DeepAgent to DeepAgent three-round workflow.` → INPUT_REQUIRED。
2. `round-2-confirmed: account list has been provided` → INPUT_REQUIRED。
3. `round-3-confirmed: transfer confirmation has been provided` → COMPLETED，Agent A 总结 B 的结果。

REST 同样使用这三段文本和固定 `conversation_id`，不需要传 Task ID。第二、三轮由所选实例根据 `conversation_id` 定位影子任务、恢复远端 B 的 Task ID，并在内部 A2A 调用时携带它；最终结果恢复本地工作流 Agent。原 B 不搬迁、不复制。

## Versatile 业务三轮工作流

请求内容参考 [业务示例 README](../agentcore-ext-remote-a2a-tool-demo/README.md) 的 A2A、REST 三轮请求：查询银行卡余额 → 提供银行卡信息 → 提供余额查询结果。

- REST：请求 `/v1/query?workspace_id=11&type=controller`，body 的 `agent_id` 使用 `banking-assistant`；不能照抄原文业务字段值 `main_planner` 作为 Runtime 路由 ID。其他 `input`、`custom_data`、每轮 `messages` 和会话字段保留。下游 HTTP 的 `main_planner` 由 Versatile URL 配置确定。
- A2A：请求 `/a2a/agents/banking-assistant`，完整保留原文 `params.metadata`，尤其 `query.workspace_id`、`query.type` 和 `body.custom_data`。续轮携带同一个父 `taskId` 与 `contextId`。
- 本例默认使用此实例，REST 可省略 `agent_id`，A2A 使用 `/a2a`。

该流程是 A→Versatile B→业务 HTTP 服务，不能用 DeepAgent B 的 `ask_user` 中断结果代替验证。

## 隔离边界

Runtime Task、影子任务及局部组件按注册 ID 隔离；业务会话 ID 不编码、不转换。不同 Core ID 可以区分 Core Agent 状态，但 Core 的整个 session release 沿原机制；需要独立 reset 生命周期时使用不同业务会话 ID。调用同一个远端 B 时，也应使用不同业务会话 ID 避免复用 B 的原会话。

Custom REST 本期只使用默认实例，不支持实例选择。当前示例没有安装自定义 REST 转换器。

## 验证

使用前面的请求示例和两个原例 README，分别检查以下项目。每个独立旅程使用新的业务会话 ID，并完整保存每轮请求和响应。

| 检查项 | 预期 |
|---|---|
| 实例清单、默认/具名 Card | 清单包含三个注册 ID，默认值为 banking-assistant，Card 地址指向相应入口 |
| 银行工作流 REST/A2A，同步/流式，默认/具名 | 与原银行 Agent A 对照，三轮为 INPUT_REQUIRED、INPUT_REQUIRED、COMPLETED |
| DeepAgent 工作流 REST/A2A，同步/流式 | 使用 deepagent-workflow，与原 DeepAgent Agent A 对照，三轮状态相同 |
| 数据实例 REST/A2A，同步/流式 | 使用 data-assistant，10、20、30 的总额为 60、均值为 20，含 DATA_ANALYSIS 标记 |
| 默认 REST 的 agent_id 缺省或 null | 均进入 banking-assistant；URL query 不覆盖 body 的实例选择 |
| A2A GetTask 与跨实例查询 | 原入口可查询自己的 Task；其他实例不能查询该 Task |
| 活动 Task 的 SubscribeToTask | 事件归属于原实例和 Task；完成 Task 再订阅返回 SDK -32004，不计为订阅成功 |

A2A 续轮显式携带首轮返回的父 `taskId`；仅复用 `contextId` 不保证续跑原 Task。REST 按相同 `conversation_id` 定位影子任务续轮。

验证比较协议封装、状态和控制事件，模型文本、随机 ID、分片数量及模型选择的准备工具调用可能不同。完整响应应保留这些差异，不应过滤事件来得到一致结论。请求会触发真实模型调用；Card 就绪不能代替业务验证。
