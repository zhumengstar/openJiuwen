# Hosted ReAct Travel Demo

一个 Runtime 托管两个真实 ReActAgent，通过 `/a2a/agents/<agentId>` 或 Query 请求体的 `agent_id` 选择实例。
模型与实例目录配置见 `src/main/resources/application.yml`。

远端响应展示、工具结果提取与异步回调的接入和配置见 [REMOTE_RESPONSE.md](REMOTE_RESPONSE.md)。
