# 单 Runtime 双 DeepAgent 研究协作

基于 `multi_deep_research_hosted_demo` 新建的独立示例，保留 `HostedAgentDefinitions`、`JiuwenCoreAgentExtHandler` 和 Spring Boot fat JAR。业务为**企业知识库检索方案选型**：Agent A 理解需求，委派 Agent B 查询和核查资料，收到结果后计算成本并生成建议。

```text
客户端 → Agent A → Runtime HTTP A2A → 同进程 Agent B
                                      ├─ search_sources
                                      └─ read_source
客户端 ← 选型报告 ← Agent A ← 核查结果 ──┘
                    └─ calculate_tco
```

| 注册 ID | Core ID | 职责 | 专属工具 | 默认 workspace |
| --- | --- | --- | --- | --- |
| agent-a（默认） | research-analyst-core | 需求分析、委派研究、成本比较和报告 | calculate_tco、Runtime 注入的 agent-b | target/research-collaboration-workspaces/agent-a |
| agent-b | research-evidence-core | 检索资料、核查事实和限制、返回成本假设 | search_sources、read_source | target/research-collaboration-workspaces/agent-b |

两个 Agent 是同一 JVM 中的不同 DeepAgent 对象。A 调用 B 经过 Runtime 的 HTTP A2A 路由、任务与返回机制，不直接调用 B 的 Java 方法。B 返回结果后由 A 继续执行；B 不反向发起委派，因此不会形成递归循环。

实例级目录在 `openjiuwen.service.a2a.agents.agent-a.remote-agents` 下，仅给 A 安装 `agent-b` 工具。发现基址是 `http://127.0.0.1:18098/a2a/agents/agent-b`，Runtime 追加 `/.well-known/agent-card.json`，再使用 Card 声明的地址调用 B。未配置全局 remote-agents，B 不继承其他远端工具。

## 业务资料与工具

两个 Prompt 位于 `src/main/resources/prompts/`，各自独立并随 JAR 打包。`research/knowledge-base.json` 包含 PostgreSQL、OpenSearch、Redis Search 的官方文档摘要、来源 URL、已知限制及演示规划成本。B 必须检索并读取完整记录后返回材料；A 必须根据 B 的材料调用 `calculate_tco`，使用十进制定点计算：

```text
总成本 = (每月基础设施费 + 每月运维费) × 评估月数 + 一次性迁移费
```

这是可重复运行的研究业务示例：工具真实执行查询和计算，Agent 使用真实 LLM，通信使用真实 A2A；资料来源是打包的文档摘要，不是实时联网搜索。成本是内部演示预算假设，不是官方报价或性能测量。用于状态持久化的 Redis 与资料中介绍的 Redis Search 方案是两个不同用途；运行本例只需要普通 Redis server，无需 Search 模块。

可通过外部配置覆盖 `openjiuwen.demo.research.knowledge-base` 或两个 Agent 的 `prompt`，使用 `file:/绝对路径` 资源；默认运行完全不依赖源码目录。修改知识库时保持现有 JSON 字段结构。工具只读资料，不写入共享业务数据。

## 构建和交付

需要 JDK 17+、Maven，以及匹配版本的 Core 0.1.16、Runtime 0.1.3、Runtime Ext 0.1.2 依赖。Runtime/Ext 制品必须包含 hosted 实例级 remote-agents 支持；如果同版本本地制品较旧，应先安装对应源码构建的制品。

从仓库根目录构建：

```powershell
mvn -f common/example/multi_deep_research_collaboration_demo/pom.xml package
```

交付 `target/multi-deep-research-collaboration-demo-0.1.1.jar` 即可。JAR 包含运行依赖、Prompt、研究资料、LLM 非敏感默认配置和 Redis 配置。部署机器需要能够访问 LLM 服务，且工作目录可写。

如果部署同事要制作 Docker 镜像，请同时交付 `deploy/` 目录。该目录提供基于已构建 JAR 的 Dockerfile、Compose 文件和外部配置模板；镜像不包含 LLM/Redis 密钥。具体步骤见 [Docker 部署说明](deploy/README.md)。

拿到源码后在 WSL 中验证 Redis、Agent A/B 多轮追问和 A→B 业务链路，可按[无 jq 的 WSL 业务验证手册](deploy/WSL-VERIFICATION.md)逐步执行。

默认模型为 `OpenAI` 兼容协议、`https://api.deepseek.com/v1`、`deepseek-v4-pro`，SSL 验证默认 `false`，与本例提供的连接参数一致；可以用 `LLM_SSL_VERIFY=true` 覆盖。API Key 没有写入源码或 JAR，必须由部署环境提供：可以注入 `LLM_API_KEY`，也可以通过外部 YAML 配置 `openjiuwen.demo.research.llm.api-key`。未提供 Key 会在启动时明确失败，不会改用假模型。

在已有 `LLM_API_KEY` 环境变量的终端中启动（也可改用外部 YAML，见下文 Docker 部署说明）：

```powershell
java -Dfile.encoding=UTF-8 -jar multi-deep-research-collaboration-demo-0.1.1.jar
```

默认 HTTP 端口为 `18098`。workspace 相对于启动工作目录创建，A/B 必须使用不同且不互相嵌套的目录。

| 环境变量 | 默认值 / 用途 |
| --- | --- |
| LLM_API_KEY | 必填，无默认值 |
| LLM_API_BASE / LLM_MODEL / LLM_PROVIDER | 上述模型默认值 |
| LLM_SSL_VERIFY | false |
| LLM_TIMEOUT_SECONDS / LLM_MAX_RETRIES | 单次模型调用 120 秒 / 2 次重试 |
| RESEARCH_PORT | 18098；默认发现地址随 server.port 同步变化 |
| RESEARCH_PUBLIC_URL | http://127.0.0.1:${server.port}；Card 中声明的服务基址 |
| RESEARCH_AGENT_B_URL | http://127.0.0.1:${server.port}/a2a/agents/agent-b；B 的发现基址 |
| RESEARCH_AGENT_A_WORKSPACE / RESEARCH_AGENT_B_WORKSPACE | 上表所列独立目录 |
| RESEARCH_AGENT_A_MAX_ITERATIONS / RESEARCH_AGENT_B_MAX_ITERATIONS | 各 8 |
| RESEARCH_COMPLETION_TIMEOUT_SECONDS | Agent 和 A2A 任务超时默认 600 秒 |
| RESEARCH_REMOTE_TIMEOUT_SECONDS | A→B 调用超时默认 600 秒 |

若希望从其他机器直接使用 Card 访问服务，将 `RESEARCH_PUBLIC_URL` 设为可达的服务基址（只含协议、主机、端口和可选部署前缀），A2A 调用会使用该 Card 声明的地址；确保本进程也能访问该地址。默认仅在本机回环通信，不需要第二个 Agent 服务。

## Redis 开关

默认使用内存 checkpoint，不连接 Redis。启用 Redis 时激活 `redis-checkpointer` profile。JAR 内的 `application-redis-checkpointer.yml` 已设置默认连接：`127.0.0.1:6380`、DB 0、超时 3000ms、TTL 86400 秒；如地址不同，可用部署目录中的外部 YAML 覆盖，不需要导入 Redis 环境变量。

如 Redis 设置了密码，在 JAR 所在的工作目录创建 `config/application-redis-checkpointer.yml`，内容可参考仓库中的 `config/application-redis-checkpointer.yml.example`。在该文件里填写 host、port、database 和密码；密码只保存在部署机器，不要提交到代码仓库或写入 JAR。Spring 默认 `CredentialDecryptor` 为 passthrough，因此该配置项填写 Redis 明文密码，YAML 字符串建议加引号。

启动时添加 profile，并让 Spring 加载工作目录下的外部配置目录：

```bash
java -Dfile.encoding=UTF-8 -jar multi-deep-research-collaboration-demo-0.1.1.jar \
  --spring.profiles.active=redis-checkpointer \
  --spring.config.additional-location=optional:file:./config/
```

也可把连接参数直接写在 JAR 所带的 `application-redis-checkpointer.yml` 后重新打包，但这会把配置（包括密码）放进 JAR，不适合含凭据的部署。外部配置中的密码不要再通过 `REDIS_PASSWORD` 环境变量重复设置。

启用后复用 Runtime 的 Redis 中间件，持久化 Core checkpoint 和 A2A task/影子任务；DeepAgent 未显式选择 Todo 存储时由 adapter 对齐 Redis。Runtime task 存储按应用名、注册 ID 分 namespace，Core 状态使用独立 Core ID。workspace 仍是独立文件目录，Redis 开关不表示把所有文件和 JVM 内存状态迁移到 Redis，也不保证运行中的模型调用在重启后自动续跑。

本地可用 Docker 启动 WSL 中可访问的 Redis：

```bash
docker run -d \
  --name multi-deep-research-redis \
  --restart unless-stopped \
  -p 6380:6379 \
  -v multi-deep-research-redis-data:/data \
  redis:7-alpine \
  redis-server --requirepass 'REPLACE_WITH_YOUR_REDIS_PASSWORD' --appendonly yes
docker exec multi-deep-research-redis redis-cli -a 'REPLACE_WITH_YOUR_REDIS_PASSWORD' ping
```

上面将宿主机 6380 映射到容器 6379，以避开常见的本机 6379 占用；应用连接 `127.0.0.1:6380`。Docker 与 Agent 若都运行在同一个 WSL 发行版中，可按实际 Docker 网络改为容器网络地址或使用 Docker Compose 网络名。Redis 密码需要与外部 YAML 中的 `encrypted-password` 一致。

Docker 部署时，应用容器里的 `127.0.0.1` 不是 Docker 宿主机。部署包模板使用 `host.docker.internal:6380` 连接发布在宿主机上的 Redis；如果 Redis 是 Compose 中的另一个服务，应改为 Redis 服务名和容器端口。LLM Key 与 Redis 连接信息都写入部署主机的外部 YAML，再只读挂载到容器，操作步骤见 [deploy/README.md](deploy/README.md)。

## 服务调用

业务可通过 Runtime 的 A2A JSON-RPC 接口调用。A、B 使用各自的具名 endpoint，因此 URL 已经确定目标 Agent，不需要在请求体里再传 Agent ID：

```text
http://127.0.0.1:18098/a2a/agents/agent-a
http://127.0.0.1:18098/a2a/agents/agent-b
```

`/v1/query` 仍作为兼容性 REST 接口保留；下面的验证命令统一使用具名 A2A endpoint。A→B 的委派由 Runtime 关联，不需要调用方手工再请求 B。

### 多轮追问与恢复

A 和 B 都使用 `AskUserTool` 与本 demo 的 `ResearchAskUserRail`（基于框架 `AskUserRail`，额外拒绝空/非法问题参数）。缺少必填信息时，A2A 响应任务会进入 `TASK_STATE_INPUT_REQUIRED`，而不是提前调用业务工具。非流式 `SendMessage` 返回完整 JSON，便于提取挂起任务的 `task.id` 与 `task.contextId`；后续续传在同一个 Agent endpoint 的 `message` 中带回这两个值。

```bash
BASE_URL=http://127.0.0.1:18098
A_CONTEXT_ID=selection-multi-001
A_RESPONSE_1=/tmp/research-agent-a-round-1.json

# A：故意缺少人数、预算和评估周期；预期任务状态为 TASK_STATE_INPUT_REQUIRED。
curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-a" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON | tee "$A_RESPONSE_1"
{
  "jsonrpc": "2.0",
  "id": "selection-multi-a-r1",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "selection-multi-a-message-1",
      "contextId": "$A_CONTEXT_ID",
      "parts": [{"text": "请比较 PostgreSQL、OpenSearch 和 Redis Search 的企业知识库检索方案，重点关注中文全文检索和未来向量检索。"}]
    }
  }
}
JSON

# 从首轮 A2A Task 响应中取续传所需的 taskId/contextId。
A_TASK_ID=$(jq -er '.result.task.id' "$A_RESPONSE_1")
A_CONTEXT_ID=$(jq -er '.result.task.contextId' "$A_RESPONSE_1")
A_RESPONSE_2=/tmp/research-agent-a-round-2.json

# A：在原 task 上补齐字段。若仍为 INPUT_REQUIRED，继续使用响应中的 taskId/contextId 续传。
curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-a" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON | tee "$A_RESPONSE_2"
{
  "jsonrpc": "2.0",
  "id": "selection-multi-a-r2",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "selection-multi-a-message-2",
      "taskId": "$A_TASK_ID",
      "contextId": "$A_CONTEXT_ID",
      "parts": [{"text": "企业规模200人，每月预算4000元，评估周期36个月。"}]
    }
  }
}
JSON
```

如果第二轮只补充部分字段，仍会返回 `TASK_STATE_INPUT_REQUIRED`，继续用原 `taskId` 与 `contextId` 补剩余字段。字段齐全后，A 才会调用 B 和 `calculate_tco`。A 委派期间如果 B 也需要澄清，Runtime 会保存 A 侧 shadow task；调用方仍然只向 A 的具名 endpoint 续传，不要改发给 B。

如果已具备全部业务信息，也可以直接执行与你原来 `stream:true` 请求等价的 A2A 流式 smoke test：

```bash
curl -sS -N --max-time 900 \
  -X POST "$BASE_URL/a2a/agents/agent-a" \
  -H 'Content-Type: application/json' \
  -H 'Accept: text/event-stream' \
  --data-binary @- <<'JSON' | tee /tmp/research-agent-a-stream.sse
{
  "jsonrpc": "2.0",
  "id": "selection-wsl-002-a2a",
  "method": "SendStreamingMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "selection-wsl-002-message-1",
      "contextId": "selection-wsl-002",
      "parts": [{"text": "request_id=selection-wsl-002。请为200人的企业知识库比较 PostgreSQL、OpenSearch 和 Redis Search。我们已有 PostgreSQL，主要需求是中文全文检索，未来可能增加向量检索，每月预算4000元，按36个月评估。请先核查资料，再计算成本，最后给出技术选型建议。"}]
    }
  }
}
JSON
```

该请求的 URL 已经选择了 Agent A；请求体没有 `agent_id`。A 内部会通过 Runtime 的远程 A2A 工具调用 Agent B。

直接验证 B 的追问时，使用新的会话 ID，并故意不提供研究目标或产品范围：

```bash
B_CONTEXT_ID=evidence-multi-001
B_RESPONSE_1=/tmp/research-agent-b-round-1.json

curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-b" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON | tee "$B_RESPONSE_1"
{
  "jsonrpc": "2.0",
  "id": "evidence-multi-b-r1",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "evidence-multi-b-message-1",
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
  "id": "evidence-multi-b-r2",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "evidence-multi-b-message-2",
      "taskId": "$B_TASK_ID",
      "contextId": "$B_CONTEXT_ID",
      "parts": [{"text": "请比较 PostgreSQL、OpenSearch 和 Redis Search，用于200人企业知识库的中文全文检索，并考虑未来向量检索。"}]
    }
  }
}
JSON
```

这里使用 `jq` 读取非流式首轮响应中的 `result.task.id` 和 `result.task.contextId`。如改用流式 `SendStreamingMessage`，则从 SSE 的任务状态事件中读取 `taskId`/`contextId`，续传字段与 endpoint 规则相同。

A2A 默认入口 `/a2a` 指向 A；具名入口是 `/a2a/agents/agent-a` 和 `/a2a/agents/agent-b`。默认 Card 为 `/.well-known/agent-card.json`，两个具名 Card 分别为 `/a2a/agents/agent-a/.well-known/agent-card.json` 和 `/a2a/agents/agent-b/.well-known/agent-card.json`。同进程目录在应用启动后发现 B；待启动日志出现 `Discovered remote agent 'agent-b'` 后发起业务请求。仅 Card 可访问不代表模型业务成功。

工具执行日志带 `research-tool agent=agent-a|agent-b tool=...`，Runtime 同时记录 remote invocation 的目标与状态。追问时重点观察 A2A 响应中的 `TASK_STATE_INPUT_REQUIRED`、`ask_user` 和 shadow task 日志；字段齐全后应看到 B 的 `search_sources`/`read_source` 以及 A 的 `calculate_tco`。依赖的默认日志配置写入工作目录下的 `logs/run/run.log` 等目录，也会输出到控制台。

## 本机 Windows 启动说明

如果本机 JDK 报 `Unable to establish loopback connection` / `UnixDomainSockets ... Invalid argument`，可指定已存在的短临时目录并优先使用 IPv4：

```powershell
New-Item -ItemType Directory -Force C:/Temp/research-jdk | Out-Null
java -Dfile.encoding=UTF-8 -Djdk.net.unixdomain.tmpdir=C:/Temp/research-jdk -Djava.net.preferIPv4Stack=true -jar multi-deep-research-collaboration-demo-0.1.1.jar
```

这是本机 JDK socket 环境的启动参数，正常部署环境无需添加。

在 WSL 中启动时，建议在同一条 WSL shell 命令中 `export` 配置，不要依赖 PowerShell 的 `WSLENV` 跨环境传递：

```bash
export LLM_PROVIDER=OpenAI
export LLM_API_BASE=https://api.deepseek.com/v1
export LLM_API_KEY='在此填写密钥'
export LLM_MODEL=deepseek-v4-pro
export LLM_SSL_VERIFY=false
java -Dfile.encoding=UTF-8 -jar multi-deep-research-collaboration-demo-0.1.1.jar
```
