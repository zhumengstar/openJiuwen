# DeepAnalyze 部署指南

本文面向希望从源码部署 DeepAnalyze 的开发者。当前采用 **TS + Java Agent 分层部署**：TS 负责业务 API、知识库和前端；Java 负责远程 Agent 执行。

DeepAnalyze TS 仓库与 Java Agent 仓库是两个独立项目。本文假设它们被克隆到同一台机器的相邻目录：

```text
workspace/
├── DeepAnalyze/       # TS 前后端，本仓库
└── agent-solution/    # Java Agent 执行层，独立仓库
```

实际目录名可以不同，下文用 `<agent-solution>` 表示 Java 仓库路径。

## 1. 架构与部署模式

```text
Browser
  │
  ▼
Frontend (Vite + React, 3000)
  │
  ▼
TS Backend (Hono, 21000)
  ├── 业务 API：sessions / knowledge / reports / settings
  ├── 知识工程：上传、解析、索引、检索、Wiki
  └── AgentEngine -> Java Agent Service (8192)

PostgreSQL + pgvector
  ├── TS：业务数据、知识库、向量索引
  └── Java：会话、技能、设置等共享数据的只读访问

Java Agent Service
  ├── A2A / DA 兼容 API
  ├── Redis：任务状态、断线重连与检查点
  └── OpenAI-compatible LLM
```

### 运行模式

DeepAnalyze 使用 TS + Java 分层部署。TS 保留业务 API 与知识工程，Agent 执行固定通过远程 Java Agent Service 完成，需要 Java、Redis、LLM 和共享 PostgreSQL。

### 职责边界

- TS 保留前端、业务 API、知识工程、文档解析、检索和设置管理。
- Java 负责 Agent 执行、任务状态和工具执行链路。
- Java 直连共享 PostgreSQL，不回调 TS HTTP API。
- SSE 事件由 TS 转发给前端，前端不需要直接访问 Java。

## 2. 环境要求

### TS 项目

- Node.js >= 18，推荐 20 LTS。
- npm 或其他兼容包管理器。
- PostgreSQL，必须支持 `pgvector`。
- `zhparser` 可选。缺失时中文全文检索退化为默认分词，应用仍可启动。
- OpenAI、Anthropic-compatible、Ollama 或其他项目支持的模型服务。

### Java Agent 项目

- JDK 17 或更高版本；官方运行镜像使用 Temurin 21 JRE。
- Maven 3.9+。
- Redis 6+ 或 7+。
- OpenAI-compatible Chat Completions 端点。
- 可访问 TS 使用的同一个 PostgreSQL 逻辑库。

### 可选重依赖

MinerU、Docling、PaddleOCR-VL、GLM-OCR 等解析/OCR 服务不是基础安装的必要条件。它们主要影响文档上传解析质量与速度，可以在服务启动后通过设置页或配置接入。首次使用前请确认机器资源，尤其 GPU 显存和模型下载体积。

## 3. TS 服务基础安装

### 3.1 准备代码

```bash
git clone <DeepAnalyze TS repository URL> DeepAnalyze
cd DeepAnalyze
npm install
```

### 3.2 准备配置

```bash
cp .env.example .env
cp config/default.yaml.example config/default.yaml
```

编辑 `.env`，至少确认：

```text
PORT=21000
PG_HOST=localhost
PG_PORT=5432
PG_DATABASE=deepanalyze
PG_USER=deepanalyze
PG_PASSWORD=<PG_PASSWORD>

AGENT_ENGINE_URL=http://localhost:8192
```

编辑 `config/default.yaml`，替换模型端点、模型名和 API Key。也可以先完成安装，再在 Web 设置页中配置模型。

### 3.3 启动 PostgreSQL

方式一，使用项目自带的开发 Compose：

```bash
docker compose -f docker-compose.dev.yml up -d postgres
```

该方式使用 `pgvector/pgvector:pg17` 预构建镜像，不含 `zhparser`。

方式二，使用已有 PostgreSQL：

```sql
CREATE DATABASE deepanalyze;
```

数据库账号需要对目标库有建表和迁移权限。`vector` 扩展通常由应用启动时的迁移流程创建；如果使用受限的云数据库，请先确认该实例支持 pgvector，且账号有 `CREATE EXTENSION` 权限，或由管理员预先创建。

### 3.4 启动后端

```bash
npm run dev
```

`npm run dev` 会通过 Node 的 `--env-file=.env` 读取项目根目录 `.env`。如果改用 `npm start`，请先在当前 shell 中导出所需环境变量，或使用进程管理器注入；它不会自动加载 `.env`。

健康检查：

```bash
curl http://localhost:21000/api/health
```

### 3.5 启动前端

开发模式：

```bash
cd frontend
npm install
npm run dev
```

生产构建：

```bash
cd frontend
npm run build
npx vite preview
```

也可以使用根目录 Compose 同时启动 TS 前后端、PostgreSQL 和 Ollama：

```bash
docker compose up -d --build
```

默认访问地址：

- 前端：`http://localhost:3000`
- 后端 API：`http://localhost:21000`

## 4. TS + Java Agent 部署

### 4.1 准备共享 PostgreSQL

TS 与 Java 必须访问同一个逻辑库。建议为每套环境创建独立数据库，避免不同版本的数据表混用：

```sql
CREATE DATABASE deepanalyze_<env>;
```

不要复用旧版本或其它项目的库直接做新环境测试，除非你确认会执行兼容迁移并接受数据变更风险。

TS `.env` 示例：

```text
PG_HOST=localhost
PG_PORT=5432
PG_DATABASE=deepanalyze
PG_USER=deepanalyze
PG_PASSWORD=<PG_PASSWORD>
```

Java 连接使用 JDBC URL：

```text
jdbc:postgresql://localhost:5432/deepanalyze
```

如果 Java 与 PostgreSQL 不在同一台机器，请替换为内网地址，并确保数据库只对受信网段开放。

### 4.2 构建和启动 Java Agent

在 `<agent-solution>` 仓库根目录执行：

```bash
mvn -f common/agent-runtime-ext-java/pom.xml clean install -DskipTests
mvn -f common/agents/deepanalyze-java/pom.xml clean package -DskipTests
```

生成的可执行 JAR 位于：

```text
common/agents/deepanalyze-java/engine/target/deepanalyze-engine-*-exec.jar
```

可以直接运行。以下命令以 Linux/macOS shell 为例；Windows 用户可使用 PowerShell 等价写法，或直接使用后面的 Docker 方式：

```bash
cd common/agents/deepanalyze-java

SERVER_PORT=8192 \
LLM_API_KEY=<LLM_API_KEY> \
DA_MODEL_PROVIDER=openai \
DA_MODEL_BASE_URL=https://llm.example.com/v1 \
DA_MODEL_NAME=<LLM_MODEL> \
REDIS_HOST=localhost \
REDIS_PORT=6379 \
DEEPANALYZE_AUTH_ENABLED=true \
DA_ENGINE_SECRET=<ENGINE_SECRET> \
DEEPANALYZE_DATA_PG_ENABLED=true \
DA_PG_JDBC_URL=jdbc:postgresql://localhost:5432/deepanalyze \
DA_PG_USER=deepanalyze \
DA_PG_PASSWORD=<PG_PASSWORD> \
DA_DATA_DIR=/absolute/path/to/deepanalyze/data \
java -jar engine/target/deepanalyze-engine-*-exec.jar
```

也可以构建 Docker 镜像：

```bash
cd common/agents/deepanalyze-java
docker build -t deepanalyze-java:latest -f deploy/Dockerfile .
```

示例：

```bash
docker run -d --name deepanalyze-agent \
  -p 8192:8192 \
  -e LLM_API_KEY=<LLM_API_KEY> \
  -e DA_MODEL_PROVIDER=openai \
  -e DA_MODEL_BASE_URL=https://llm.example.com/v1 \
  -e DA_MODEL_NAME=<LLM_MODEL> \
  -e REDIS_HOST=<REDIS_HOST> \
  -e REDIS_PORT=6379 \
  -e DEEPANALYZE_AUTH_ENABLED=true \
  -e DA_ENGINE_SECRET=<ENGINE_SECRET> \
  -e DEEPANALYZE_DATA_PG_ENABLED=true \
  -e DA_PG_JDBC_URL=jdbc:postgresql://<PG_HOST>:5432/deepanalyze \
  -e DA_PG_USER=deepanalyze \
  -e DA_PG_PASSWORD=<PG_PASSWORD> \
  -v /absolute/path/to/deepanalyze/data:/data:ro \
  -e DA_DATA_DIR=/data \
  deepanalyze-java:latest
```

> Java 读取模型配置发生在服务启动时。TS Web 设置页中的模型变更目前不会自动同步到 Java，修改 Java 的 `DA_MODEL_*` 或 `LLM_API_KEY` 后需要重启 Java 服务。

> Java 配置中的外部沙箱通道默认启用，默认地址为 `JIUWENBOX_URL=http://jiuwenbox-service:8321`。如果需要执行代码、文件或其它受沙箱治理的工具，请部署可达的 JiuwenBox 服务并覆盖该地址；只验证模型连通和基础 Agent 流程时可以暂不部署，但相关工具会不可用。

### 4.3 Redis 的作用

Java 侧 Redis 用于：

- A2A TaskStore：保存任务状态，支持状态查询和 SSE 断线重连。
- Agent 检查点：保存执行过程检查点，默认 TTL 为 7 天。
- Todolist 等 KV 数据。

基础安装可以运行一个独立 Redis：

```bash
docker run -d --name deepanalyze-redis \
  -p 127.0.0.1:6379:6379 \
  redis:7-alpine
```

多套环境或多个 Java 实例不要共用同一个 Redis DB。请为每套部署使用独立 Redis，或至少配置不同的 Redis database。Java 当前 A2A 任务键前缀是固定的，共用同一 DB 会带来任务状态串读风险。

### 4.4 配置 TS 远程 Agent 服务

编辑 TS 项目 `.env`：

```text
AGENT_ENGINE_URL=http://localhost:8192
AGENT_ENGINE_SECRET=<ENGINE_SECRET>
AGENT_ENGINE_TIMEOUT=300000
```

如果 TS 后端运行在 Docker 容器中，而 Java 运行在宿主机，`localhost` 指向的是 TS 容器自身，需要改为容器可访问的宿主机地址，例如：

```text
AGENT_ENGINE_URL=http://host.docker.internal:8192
```

在 Linux Docker 环境中，还需确保后端容器可以解析 `host.docker.internal`，或直接使用 Docker 网络、内网 IP 或反向代理域名。

如果使用根目录 `docker-compose.yml` 启动 TS 后端，请确认 `backend.environment` 中显式传入 `AGENT_ENGINE_*` 变量，或使用 Compose override 文件。仅修改项目根目录 `.env` 不会自动把这些变量注入已定义的 backend 容器。

修改后重启 TS 后端。前端仍然只需要访问 TS 后端，不需要配置 Java 地址。

### 4.5 验证 Java

```bash
curl http://localhost:8192/ready
curl http://localhost:8192/.well-known/agent-card.json
```

`/ready` 会返回模型、PG、媒体目录、工具注册等组件状态。生产部署中应至少确认：

- `status` 为 `ready`。
- model 为 `up`。
- pg 为 `up` 或按部署决策明确为禁用。
- toolRegistry 状态符合预期。

Agent Card 返回 JSON 即说明 Java HTTP 服务已启动。

## 5. 前端与网络部署

### 5.1 API 地址

开发环境下，前端开发服务器通常将 API 请求代理到 `http://localhost:21000`。生产 Docker Compose 中前端通过 Nginx 容器将 `/api` 和 `/ws` 代理到后端服务。

如果前端需要直接访问独立后端域名，请在构建或部署前端时设置：

```text
VITE_API_URL=https://api.deepanalyze.example.com
```

该值会被打包进静态资源，修改后需要重新构建前端。

### 5.2 反向代理建议

生产环境建议：

- 前端和 TS API 通过 HTTPS 暴露。
- Java `/agent/**` 与 `/a2a` 仅部署在私网，只允许 TS 后端访问。
- PostgreSQL 和 Redis 不直接暴露公网。
- 反向代理保留 SSE 长连接，关闭响应缓冲。

Nginx SSE 关键配置示例：

```nginx
location /api/ {
    proxy_pass http://backend:21000;
    proxy_http_version 1.1;
    proxy_buffering off;
    proxy_read_timeout 3600s;
}
```

## 6. 模型服务配置

### TS 侧

TS 侧模型在 `config/default.yaml` 或 Web 设置页中配置。常见 OpenAI-compatible 配置：

```yaml
models:
  main:
    provider: openai-compatible
    endpoint: https://llm.example.com/v1
    model: <LLM_MODEL>
    apiKey: <LLM_API_KEY>
    supportsToolUse: true
```

知识库向量化还需要 embedding 模型。使用 Ollama 时可以配置：

```yaml
embedding:
  provider: openai-compatible
  endpoint: http://localhost:11434/v1
  model: bge-m3
  dimension: 1024
```

### Java 侧

Java 当前要求在启动时提供模型配置：

```text
DA_MODEL_PROVIDER=openai
DA_MODEL_BASE_URL=https://llm.example.com/v1
DA_MODEL_NAME=<LLM_MODEL>
LLM_API_KEY=<LLM_API_KEY>
```

`DA_MODEL_BASE_URL` 应包含 OpenAI-compatible API 的 `/v1` 前缀，具体以模型网关文档为准。

## 7. 安全边界

1. **不要提交密钥**。`.env`、`config/default.yaml`、环境变量文件都应保持在版本控制之外。
2. **启用 Java 服务间认证**。生产环境设置 `DEEPANALYZE_AUTH_ENABLED=true`，并在 TS 与 Java 两侧配置相同的 `DA_ENGINE_SECRET` / `AGENT_ENGINE_SECRET`。
3. **限制 Java 网络范围**。Java 不应直接暴露给浏览器或公网。
4. **数据库最小权限**。TS 账号需要迁移和业务写入权限；Java 当前共享 PG 数据面按设计为只读访问，可使用只读权限的账号。
5. **Redis 隔离**。不同环境使用不同 Redis 实例或 DB，并开启认证和网络访问控制。
6. **HTTPS**。公网部署必须使用 TLS；自签证书或企业代理场景请配置受信 CA，而不是直接关闭证书校验。
7. **上传目录权限**。`DATA_DIR` 中包含上传文档和派生数据，应仅授予服务和备份进程访问权限。

## 8. 升级与数据保护

升级前必须备份 PostgreSQL 和 `DATA_DIR`：

```bash
pg_dump --format=custom --file deepanalyze-before-upgrade.dump \
  --host <PG_HOST> --port 5432 \
  --username <PG_USER> <PG_DATABASE>
```

注意：

- 不同版本可能包含自动迁移，升级前不要跳版本直接操作生产库。
- `DATA_DIR` 中的上传文件和数据库记录存在关联，恢复时必须成对恢复。
- 若测试新版本，建议创建新的逻辑库和新数据目录，而不是覆盖旧环境。

## 9. 端到端验证清单

1. **TS 后端健康**

   ```bash
   curl http://localhost:21000/api/health
   ```

2. **前端可访问**

   打开 `http://localhost:3000`，确认页面加载、无 CORS 报错。

3. **模型配置**

   在设置页测试模型连接，或发送一次普通聊天请求。

4. **知识库**

   创建知识库，上传小型 Markdown 或 TXT 文档，等待解析与索引完成，然后在知识库界面检索一个文档中的明确事实。

5. **远程 Java Agent**

   启动 Java Agent Service 后确认：

   ```bash
   curl http://localhost:8192/ready
   ```

   然后从 Web 前端发起 Agent 任务，并在 Java 日志中看到对应任务执行记录。

6. **工具能力确认**

   Agent 工具由 Java 侧注册，原 TS 执行层工具不会自动迁移。请在 `/ready` 与 Agent Card 中确认 toolRegistry 状态，并用实际任务验证所需工具。当前 Java 工具元数据默认为空时，不能承诺自动拥有原 TS 执行层中的知识库检索工具。

## 10. 常见问题

### PostgreSQL 报 vector 扩展缺失

症状通常是迁移阶段出现 `extension "vector" does not exist`。

处理：

1. 确认数据库镜像或服务安装了 pgvector。
2. 确认当前账号可以创建扩展，或由管理员执行 `CREATE EXTENSION vector;`。
3. 云数据库请确认所选实例规格支持 pgvector。

### 中文检索效果差

应用没有 `zhparser` 时仍可启动，但中文全文检索会退化为默认分词。若需完整中文分词，可使用项目中的 `config/pg-zhparser.Dockerfile` 构建数据库镜像，或自行在 PostgreSQL 中安装 zhparser。

### TS 提示 Java 不可达

依次检查：

1. Java 是否已启动：`curl http://localhost:8192/.well-known/agent-card.json`。
2. TS `.env` 中 `AGENT_ENGINE_URL` 是否正确。
3. TS 是否运行在 Docker 中。如果是，`localhost` 不指向宿主机，应改为 `host.docker.internal`、Docker 服务名或内网地址。
4. 防火墙或安全组是否允许 TS 到 Java 的 8192 端口访问。

### Java `/ready` 中 model 为 down

常见原因：

- `LLM_API_KEY` 缺失或无效。
- `DA_MODEL_BASE_URL` 不符合网关要求，例如遗漏或多余 `/v1`。
- `DA_MODEL_NAME` 不存在。
- Java 容器无法访问外网或模型内网地址。

修改这些变量后需要重启 Java。

### Java `/ready` 中 pg 为 down 或禁用

- `DEEPANALYZE_DATA_PG_ENABLED=true` 时，检查 `DA_PG_JDBC_URL`、用户名和密码。
- 确认 Java 所在网络可以访问 PostgreSQL。
- 确认 TS 已完成首次启动和迁移，目标库中存在共享表。
- `pg` 显示为 disabled 表示未启用共享数据面；部分技能、设置和会话校验接口会返回 503，这是配置边界，不是数据库故障。

### Redis 连接失败

- 检查 `REDIS_HOST` 和 `REDIS_PORT`。
- 如果 Redis 开启认证，按 Java 仓库当前的加密口令配置方式提供凭据。
- 确认没有把不同环境部署到同一个 Redis DB。

### 前端请求 404 或 CORS 错误

- 检查 `VITE_API_URL` 是否指向正确的后端地址。
- 检查反向代理是否转发 `/api`。
- 浏览器直接访问后端时，确认后端 CORS 配置允许前端来源。

### 文档上传或解析很慢

MinerU、Docling、OCR/VLM 都是重依赖。排查方向：

- 查看对应解析服务健康状态。
- 确认模型已下载完成。
- CPU 部署解析大 PDF 会明显慢于 GPU。
- 检查反向代理和客户端上传大小限制。

### 远程 Agent 没有调用知识库工具

这不是网络问题的默认结论。远程模式下工具注册表由 Java 决定，TS 本地工具不会自动透传。若 `/ready` 显示 toolRegistry 未就绪，或 Java 工具元数据为空，需要先在 Java 侧接入相应工具，再测试知识库问答准确度。

### SSE 中断或刷新后无法恢复

- 确认反向代理关闭缓冲并延长读超时。
- Java Redis 中的任务状态仍在 TTL 内。
- TS 转发重连请求时会携带会话标识，Java 默认强制会话属主绑定；不要绕过 TS 直接重放 Java SSE 地址。

## 11. 当前限制

- Java 侧模型配置是启动时配置，不读取 TS 设置页中的实时模型配置。
- 远程模式的工具能力取决于 Java 工具注册，TS 本地知识库工具不会自动继承。
- Java 共享 PG 数据面按当前设计是只读访问，不承担业务表写入。
- `zhparser` 是可选组件，缺失时影响中文分词效果。
- 文档解析服务属于可选重依赖，默认基础安装不会自动部署所有解析后端。

## 12. 快速检查命令汇总

```bash
# TS
curl http://localhost:21000/api/health

# Java
curl http://localhost:8192/ready
curl http://localhost:8192/.well-known/agent-card.json

# PostgreSQL 容器
docker compose -f docker-compose.dev.yml ps postgres
docker compose -f docker-compose.dev.yml logs postgres

# Java 容器
docker logs -f deepanalyze-agent
```
