# Orchestrator / Developer A2A Wire Contract

## 1. 目标

Developer 和 Orchestrator 使用 openJiuwen `A2AServer` 暴露标准 Agent Card、JSON-RPC Task、
流式结果和取消边界。A2A 只负责传递强类型 Builder 契约，不把模型自由文本作为控制结果。

默认入口：

| Agent | Agent Card | JSON-RPC |
| --- | --- | --- |
| Developer | `http://host:18110/.well-known/agent-card.json` | `/a2a/jsonrpc/` |
| Orchestrator | `http://host:18111/.well-known/agent-card.json` | `/a2a/jsonrpc/` |

## 2. Developer 请求与响应

A2A Message 的文本只提供任务摘要。完整 `DeveloperDelegation` 放在可信 Message metadata 的
`delegation` 字段，`context_id` 使用 `builder_session_id`。服务端用 Pydantic 严格校验 metadata，
随后把对象绑定到 openJiuwen Agent Session；模型不能通过 Tool 参数替换路径或 Descriptor。

最终 Artifact 文本是 JSON Envelope：

```json
{"kind":"developer_result","payload":{"delegation_id":"..."}}
```

`payload` 必须满足 `DeveloperResult`。错误使用 `kind=error`，只返回稳定 code 和脱敏 message。

## 3. Orchestrator 请求与响应

完整 `BuilderRequest` 放在可信 Message metadata 的 `builder_request` 字段。最终 Artifact：

```json
{"kind":"build_result","payload":{"builder_session_id":"...","status":"..."}}
```

`payload` 必须满足 `BuildResult`。大对象仍通过 `ResourceRef` 传递，不嵌入 A2A Message。

## 4. Agent 与受控 Tool

- Developer ReActAgent 只能调用 `execute_developer_delegation`；
- Orchestrator ReActAgent 只能调用 `execute_scheduling_build`；
- Tool 从可信 Session 取请求，而不是接受模型生成的路径、命令或凭据；
- 同一 Agent Task 中 Tool 最多成功执行一次；
- A2A Handler 从 Session Result Box 生成最终强类型 Artifact，忽略模型自由文本；
- 未调用 Tool 返回 `AGENT_DID_NOT_EXECUTE`，运行异常返回 `AGENT_EXECUTION_FAILED`。

## 5. 发现、调用与替换

`A2ADeveloperClient` 实现与本地 Provider 相同的 `DeveloperClient` Protocol。Orchestrator 只依赖
该 Protocol，因此通过 `SCHEDULING_DEVELOPER_A2A_URL` 即可在本地和远程 Developer 之间切换。
客户端通过 `/.well-known/agent-card.json` 自动发现 A2A 1.0 接口。

## 6. 安全要求

- metadata 不得包含 Secret；
- 服务端不把完整路径、业务规则或 Descriptor 内容放入模型 Query；
- Agent Card Schema 是发现信息，不授予文件系统权限；
- 实际写权限由 `authorized_output_root_ref` 和进程沙箱共同约束；
- A2A 失败不得回显请求内容、Prompt、异常堆栈或模型凭据。
