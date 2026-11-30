# Docker 部署包

本目录用于部署同事接收已构建的 JAR 后制作和运行 Docker 镜像。镜像只包含 JRE 与 JAR；LLM Key、Redis 地址和 Redis 密码均从宿主机挂载的 `config/` 读取，不写入镜像。

如果先在 WSL 中直接运行 JAR 并验证双 Agent 多轮业务，参见[无 jq 的 WSL 业务验证手册](WSL-VERIFICATION.md)。

## 交付内容

将以下内容放在同一个部署目录：

- `Dockerfile`
- `compose.yaml`
- `.dockerignore`
- `config/application.yml.example`
- `config/application-redis-checkpointer.yml.example`
- `multi-deep-research-collaboration-demo-0.1.1.jar`（重命名为 `app.jar`）

也可以直接把本目录整体打包，再把 JAR 放入本目录并命名为 `app.jar`。

若从完整仓库目录操作，可在本目录执行以下命令复制构建好的 JAR：

```bash
cp ../target/multi-deep-research-collaboration-demo-0.1.1.jar app.jar
```

## 配置与启动

在部署目录执行：

```bash
cp config/application.yml.example config/application.yml
cp config/application-redis-checkpointer.yml.example config/application-redis-checkpointer.yml
```

编辑两个实际配置文件：填入 LLM Key、Redis 地址和 Redis 密码。若 Redis 是运行在 Docker 宿主机并发布为 `6380:6379`，模板中的 `host.docker.internal:6380` 可用；若 Redis 是同一个 Compose 网络中的服务，将 Redis host 改为其服务名并使用容器端口（通常是 `redis:6379`）。应用容器里的 `127.0.0.1` 指向应用容器自身，不能用于连接宿主机或另一个容器中的 Redis。

限制配置文件权限，并构建、启动：

```bash
chmod 600 config/application.yml config/application-redis-checkpointer.yml
docker compose up -d --build
docker compose logs -f research-agent
```

容器会激活 `redis-checkpointer` profile，并从 `/app/config/` 加载上述外部配置。工作区与日志保存在 Docker named volumes；重新创建容器不会删除它们。对外 HTTP 端口默认是 `18098`。

## 验证服务

等待日志显示两个 Agent 已初始化且 A 已发现 B，然后先检查两个 Agent Card：

```bash
curl -sS http://127.0.0.1:18098/a2a/agents/agent-a/.well-known/agent-card.json
curl -sS http://127.0.0.1:18098/a2a/agents/agent-b/.well-known/agent-card.json
```

以下通过具名 A2A endpoint 区分目标 Agent。首轮响应应返回 `TASK_STATE_INPUT_REQUIRED`；`jq` 从非流式 `SendMessage` 响应提取 `task.id` 和 `task.contextId`，续传时把两者放回 `message`，并继续请求同一个 Agent URL。请在 WSL/Linux shell 中执行（需安装 `jq`）。

```bash
BASE_URL=http://127.0.0.1:18098
A_CONTEXT_ID=deploy-multi-a-001
A_RESPONSE_1=/tmp/deploy-agent-a-round-1.json

# Agent A：首轮故意不提供人数、预算、评估周期。
curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-a" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON | tee "$A_RESPONSE_1"
{
  "jsonrpc": "2.0",
  "id": "deploy-agent-a-r1",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "deploy-agent-a-message-1",
      "contextId": "$A_CONTEXT_ID",
      "parts": [{"text": "请比较 PostgreSQL、OpenSearch 和 Redis Search 的企业知识库检索方案，关注中文全文检索和未来向量检索。"}]
    }
  }
}
JSON

A_TASK_ID=$(jq -er '.result.task.id' "$A_RESPONSE_1")
A_CONTEXT_ID=$(jq -er '.result.task.contextId' "$A_RESPONSE_1")
A_RESPONSE_2=/tmp/deploy-agent-a-round-2.json

# Agent A：续传原 task 并补齐业务参数；完成后应触发 A→B 资料核查和成本计算。
curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-a" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON | tee "$A_RESPONSE_2"
{
  "jsonrpc": "2.0",
  "id": "deploy-agent-a-r2",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "deploy-agent-a-message-2",
      "taskId": "$A_TASK_ID",
      "contextId": "$A_CONTEXT_ID",
      "parts": [{"text": "企业规模200人，每月预算4000元，评估周期36个月。"}]
    }
  }
}
JSON
```

如果 A 第二轮仍返回 `TASK_STATE_INPUT_REQUIRED`，继续使用同一 `taskId`、`contextId` 和 `/a2a/agents/agent-a` endpoint 发送缺少的信息。每次调用使用新的 JSON-RPC `id` 和 `messageId`。

如果已具备全部业务信息，也可以直接执行完整业务的 A2A 流式 smoke test：

```bash
curl -sS -N --max-time 900 \
  -X POST "$BASE_URL/a2a/agents/agent-a" \
  -H 'Content-Type: application/json' \
  -H 'Accept: text/event-stream' \
  --data-binary @- <<'JSON' | tee /tmp/deploy-agent-a-stream.sse
{
  "jsonrpc": "2.0",
  "id": "docker-smoke-a2a-001",
  "method": "SendStreamingMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "docker-smoke-a2a-message-1",
      "contextId": "docker-smoke-a2a-001",
      "parts": [{"text": "request_id=docker-smoke-a2a-001。请为200人的企业知识库比较 PostgreSQL、OpenSearch 和 Redis Search。已有 PostgreSQL，主要需求是中文全文检索，未来可能增加向量检索，每月预算4000元，按36个月评估。请先核查资料，再计算成本，最后给出技术选型建议。"}]
    }
  }
}
JSON
```

该请求的 URL 已经选择了 Agent A，不能再添加 `agent_id`；A→B 的通信由 Runtime 自动完成。

如需独立验证 Agent B 的多轮追问，使用单独的 context 和 B 的具名 endpoint：

```bash
B_CONTEXT_ID=deploy-multi-b-001
B_RESPONSE_1=/tmp/deploy-agent-b-round-1.json

curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-b" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON | tee "$B_RESPONSE_1"
{
  "jsonrpc": "2.0",
  "id": "deploy-agent-b-r1",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "deploy-agent-b-message-1",
      "contextId": "$B_CONTEXT_ID",
      "parts": [{"text": "帮我查一下资料。"}]
    }
  }
}
JSON

B_TASK_ID=$(jq -er '.result.task.id' "$B_RESPONSE_1")
B_CONTEXT_ID=$(jq -er '.result.task.contextId' "$B_RESPONSE_1")

curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-b" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON
{
  "jsonrpc": "2.0",
  "id": "deploy-agent-b-r2",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "deploy-agent-b-message-2",
      "taskId": "$B_TASK_ID",
      "contextId": "$B_CONTEXT_ID",
      "parts": [{"text": "请比较 PostgreSQL、OpenSearch 和 Redis Search，用于200人企业知识库的中文全文检索，并考虑未来向量检索。"}]
    }
  }
}
JSON
```

停止服务：

```bash
docker compose down
```

`docker compose down -v` 会额外删除 workspace 和日志卷；除非明确要清除这些运行数据，否则不要使用 `-v`。

## 安全注意

- 不要把实际 `application.yml`、`application-redis-checkpointer.yml` 或含密钥的部署目录提交到代码仓库。
- 不要把密钥写入 Dockerfile、Compose 的 `environment`、镜像构建参数或 JAR。
- 已暴露过的 LLM/Redis 密钥应先轮换，再写入部署侧外部配置文件。
