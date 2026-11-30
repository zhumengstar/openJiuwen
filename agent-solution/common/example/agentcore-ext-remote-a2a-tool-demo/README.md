# AgentCore Ext Remote A2A Tool Demo

本示例演示两个独立 Runtime 之间的远程 A2A 工具调用：

- Agent A 使用 `JiuwenCoreAgentExtHandler`，通过 Runtime 发现的远端 Agent Card 注入远程工具。
- Agent B 使用 `VersatileAgentHandler`，接收 A2A 请求并转发到通过环境变量配置的业务服务。

示例拆分为两个可执行模块，避免一个进程同时加载两个 `@SpringBootApplication`：

```text
agentcore-ext-remote-a2a-tool-demo
|-- agent-a-deepagent-runtime
`-- agent-b-versatile-runtime
```

两个进程的应用名分别是 `agent-a` 和 `versatile-agent`。远程 Agent 名称必须与 Agent B 的应用名一致。

## 构建

在仓库根目录执行：

```powershell
mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\agent-runtime-ext-java\pom.xml" `
  -pl agent-service-adapters/agent-service-adapters-agentcore-ext -am clean install

mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\example\agentcore-ext-remote-a2a-tool-demo\pom.xml" `
  test
```

示例测试覆盖 ServiceLoader 注册、请求和 Header 保留、流式与非流式响应转换以及异常路径。

## 启动 Agent B

先准备一个可访问的业务服务地址，并通过 `VERSATILE_URL` 传入。该地址属于运行环境配置，不写入仓库。

```powershell
$env:AGENT_B_PORT = "18091"
$env:VERSATILE_URL = "<downstream-service-url>"

mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\example\agentcore-ext-remote-a2a-tool-demo\agent-b-versatile-runtime\pom.xml" `
  spring-boot:run
```

Agent B 的 Agent Card 地址：

```text
http://127.0.0.1:18091/.well-known/agent-card.json
```

## 启动 Agent A

启动前按应用配置通过环境变量传入真实大模型 key，并设置对应的 Provider、Base URL 和模型名。

```powershell
$env:AGENT_A_PORT = "18090"
$env:REMOTE_A2A_CARD_URL = "http://127.0.0.1:18091"
$env:DEEPSEEK_BASE_URL = "<model-service-url>"
$env:DEEPSEEK_MODEL = "<model-name>"
$env:DEEP_AGENT_SKILLS_DIR = "common/example/agentcore-ext-remote-a2a-tool-demo/skills"

mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\example\agentcore-ext-remote-a2a-tool-demo\agent-a-deepagent-runtime\pom.xml" `
  spring-boot:run
```

Agent A 使用 `openjiuwen.service.a2a.remote-agents` 配置触发远端 Agent Card 发现。示例 Skill 会要求模型选择匹配的远端工具，并使用 `remoteInput` 传递本轮请求。

## 调用示例

调用 Agent A 的 A2A 地址：

```text
http://127.0.0.1:18090/a2a/
```

首次请求可以使用下面的 JSON-RPC 报文。示例中的字段是公开协议和 Runtime 元数据结构；业务输入、会话标识和请求 ID 应替换为调用方自己的值：

```json
{
  "jsonrpc": "2.0",
  "id": "demo-request-1",
  "method": "SendStreamingMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "contextId": "demo-session",
      "parts": [
        {
          "text": "{\"query\":\"<request>\",\"intent\":\"<intent>\"}"
        }
      ]
    },
    "metadata": {
      "body": {
        "input": {
          "query": "<request>",
          "intent": "<intent>"
        },
        "conversation_id": "demo-session",
        "stream": true
      },
      "headers": {
        "stream": "true"
      },
      "query": {}
    }
  }
}
```

首次请求由 Agent A 调用远端工具。远端任务需要继续输入时，沿用响应中的 `contextId` 和父任务 `taskId` 发送后续请求：

```json
{
  "jsonrpc": "2.0",
  "id": "demo-request-2",
  "method": "SendStreamingMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "taskId": "<parent-task-id>",
      "contextId": "demo-session",
      "parts": [
        {
          "text": "{\"query\":\"<follow-up>\",\"intent\":\"LATEST\"}"
        }
      ]
    }
  }
}
```

如果同一轮存在多个待续接的远端工具任务，应在每个输入 Part 上指定对应的 `metadata.toolCallId`：

```json
{
  "message": {
    "role": "ROLE_USER",
    "taskId": "<parent-task-id>",
    "contextId": "demo-session",
    "parts": [
      {
        "text": "{\"query\":\"<follow-up-a>\",\"intent\":\"LATEST\"}",
        "metadata": {
          "toolCallId": "<tool-call-id-a>"
        }
      },
      {
        "text": "{\"query\":\"<follow-up-b>\",\"intent\":\"LATEST\"}",
        "metadata": {
          "toolCallId": "<tool-call-id-b>"
        }
      }
    ]
  }
}
```

每个 Part 只关联一个 pending 远端任务；不要把一个输入广播给多个任务。多轮请求继续使用同一个 `contextId`，`taskId` 使用首轮响应中的父任务 ID。

也可以调用 Agent A 的 Custom REST 入口：

```text
http://127.0.0.1:18090/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}
```

请求体和 URL 查询参数会由 Runtime 放入请求元数据，并由 Agent B 按配置转发到下游服务。请求体可以采用下面的通用形式：

```json
{
  "agent_id": "<agent-id>",
  "input": {
    "query": "<request>",
    "intent": "<intent>"
  },
  "conversation_id": "<conversation-id>",
  "stream": true,
  "custom_data": {
    "inputs": {
      "query": "<request>",
      "intent": "<intent>"
    }
  }
}
```

`custom_data` 会作为请求元数据的一部分保留，具体转发字段由 Agent B 的适配配置决定。

## 业务侧 A2A 改写

`BusinessTransportWrapper` 通过以下 ServiceLoader 资源注册：

```text
agent-a-deepagent-runtime/src/main/resources/META-INF/services/
  org.a2aproject.sdk.client.transport.spi.ClientTransportWrapper
```

该扩展演示三类可替换规则：

- 在发送前修改 A2A 请求；
- 在发送前补充或修改 HTTP Header；
- 对返回的 `TextPart`、`DataPart` 和任务更新内容做业务转换。

SDK 原有的发送、认证、重试、连接和任务聚合仍由 SDK 处理。生产应用应在包装器中增加明确的适用条件，避免对进程内所有 SDK Client 一并改写。

## 相关文件

- `agent-a-deepagent-runtime`：Agent A、远程工具注入和业务传输包装器。
- `agent-b-versatile-runtime`：Agent B 和下游服务转发配置。
- `skills/remote-versatile/SKILL.md`：示例远程工具选择提示。
