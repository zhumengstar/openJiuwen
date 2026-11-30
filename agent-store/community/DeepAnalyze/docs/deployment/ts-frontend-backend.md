# DeepAnalyze TS 前后端部署指导书

本文面向当前 `DeepAnalyze` TS 仓库的前后端部署，覆盖以下内容：

- 一体化部署：后端直接托管前端静态资源。
- 分离部署：前端独立构建，反向代理到后端 API。
- 远程 Java Agent 模式。
- 可选外部知识服务、工具平台、MinerU 远程 API。
- 常见部署问题与排查方法。

本文假设仓库根目录为 `DeepAnalyze/`。如果你同时部署 Java Agent，请参考
`docs/deployment/README.md` 中的 TS + Java Agent 部署章节。

## 1. 当前代码部署形态

```text
Browser
  |
  +--> 一体化模式
  |      |
  |      +--> TS Backend :21000
  |             |-- /api/*
  |             |-- /ws
  |             +-- frontend/dist (SPA 静态资源)
  |
  +--> 分离模式
         |
         +--> Frontend :3000
                |-- Vite dev server / Nginx
                +-- proxy /api -> TS Backend :21000
                                /ws  -> TS Backend :21000
```

当前代码同时支持两种形态：

- **一体化模式**：构建 `frontend/dist` 后，TS 后端会在 `/` 下直接返回
  `frontend/dist/index.html`，并把 `/assets/*` 映射到静态资源。适合单机部署、
  简化域名和证书配置。
- **分离模式**：前端使用 Vite 开发服务器或独立 Nginx 容器，通过 `/api` 和 `/ws`
  代理到后端。适合前后端独立扩缩容，或前端需要单独 CDN 化的场景。

### 1.1 关键端口

| 端口 | 用途 | 说明 |
| --- | --- | --- |
| `21000` | TS 后端 API | 默认端口，可由 `PORT` 修改 |
| `3000` | 前端开发服务器 / Nginx | Vite 默认端口 |
| `5432` | PostgreSQL | 需支持 `pgvector` |
| `8192` | Java Agent | 仅 `AGENT_ENGINE_MODE=remote` 时需要 |

## 2. 环境要求

### 2.1 必需

- Node.js 20 LTS 或更高版本。
- Bun 1.x，用于构建和运行生产产物。
- PostgreSQL 14+，必须支持 `pgvector`。
- 可访问的模型服务，OpenAI-compatible、Anthropic-compatible 或本地 Ollama 均可。

### 2.2 可选

- `zhparser`：中文全文检索分词。缺失时应用仍可启动，但中文检索效果会退化。
- Docker 和 Docker Compose：用于快速启动 PostgreSQL、Ollama 或分离式前端。
- Java Agent 服务：仅远程模式需要。
- 外部知识服务 / 工具平台 / MinerU：按业务需要启用。

## 3. 配置文件

### 3.1 `.env`

从示例复制：

```bash
cp .env.example .env
```

最少需要确认以下配置：

```text
PORT=21000
DATA_DIR=data
MODEL_CONFIG=config/default.yaml

PG_HOST=localhost
PG_PORT=5432
PG_DATABASE=deepanalyze
PG_USER=deepanalyze
PG_PASSWORD=<PG_PASSWORD>
```

> 注意：当前 `npm run dev` / `npm start` 不会自动读取 `.env`。如果直接使用 npm
> 脚本启动，请先在当前 shell 导出环境变量，或使用 `start.py` 启动。`start.py`
> 会读取 `.env` 并注入后端进程。

### 3.2 `config/default.yaml`

从示例复制：

```bash
cp config/default.yaml.example config/default.yaml
```

常用 OpenAI-compatible 配置示例：

```yaml
models:
  main:
    provider: openai-compatible
    endpoint: https://llm.example.com/v1
    model: <LLM_MODEL>
    apiKey: <LLM_API_KEY>
    supportsToolUse: true

  embedding:
    provider: openai-compatible
    endpoint: http://localhost:11434/v1
    model: bge-m3
    dimension: 1024
    maxTokens: 8192

defaults:
  main: main
  embedding: embedding
```

模型密钥也可以启动后在 Web 设置页配置；`.env` 与 YAML 中的值适合作为首次启动
的初始化配置。

## 4. 构建与启动

### 4.1 一体化部署（推荐单机使用）

安装依赖：

```bash
npm install
```

构建前后端：

```bash
npm run build:all
```

该命令会先构建前端，再通过 `build.ts` 构建后端。构建完成后：

- 后端产物：`dist/`
- 前端产物：`frontend/dist/`

启动生产服务：

```bash
npm run start:prod
```

等价于：

```bash
bun run dist/main.js
```

访问：

```text
http://localhost:21000
```

如果 `frontend/dist/index.html` 不存在，后端会返回：

```text
Frontend not built. Run: cd frontend && npm run build
```

### 4.2 使用 `start.py` 启动

`start.py` 会读取 `.env`，并根据是否存在 `dist/main.js` 自动选择生产模式或开发
模式。推荐在一体化部署后使用：

```bash
python start.py --no-docker --skip-frontend --port 21000
```

参数说明：

- `--no-docker`：不启动 Docker 中的 PostgreSQL 和 Ollama，适合已有数据库。
- `--skip-frontend`：跳过前端相关处理，适合已经完成 `frontend/dist` 构建。
- `--dev`：启动 Vite 开发服务器和后端热重载。

### 4.3 开发模式

后端：

```bash
npm run dev
```

前端：

```bash
cd frontend
npm install
npm run dev
```

前端访问：

```text
http://localhost:3000
```

Vite 会自动把 `/api` 代理到 `http://localhost:21000`，把 `/ws` 代理到
`ws://localhost:21000`。

### 4.4 Docker 分离部署

项目根目录的 `docker-compose.yml` 提供分离式部署：

```bash
docker compose up -d --build
```

启动后包含：

- `backend`：`http://localhost:21000`
- `frontend`：`http://localhost:3000`
- `socat-embedding`：宿主机嵌入服务端口桥接
- `postgres`：`localhost:5432`
- `ollama`：`localhost:11434`

前端 Nginx 配置已经包含：

- `/api` 反向代理到后端。
- `/ws` WebSocket 升级。
- `client_max_body_size 500m`，支持大文件上传。
- SSE 长连接支持：关闭缓冲、延长读写超时。

如果你只想启动 PostgreSQL 和 Ollama，不启动应用容器，可使用开发基础设施
Compose：

```bash
npm run services:up
```

## 5. 远程 Java Agent 模式

当前代码只支持两种 Agent 引擎模式：

```text
AGENT_ENGINE_MODE=local
AGENT_ENGINE_MODE=remote
```

`hybrid` 已经移除。配置为其他值时，后端会在启动时直接报错。

> 代码层面，如果环境变量缺失，默认值为 `remote`。但 `.env.example` 显式写入
> `AGENT_ENGINE_MODE=local`。生产部署时建议始终显式配置，避免因环境变量缺失
> 意外进入远程模式。

### 5.1 TS 侧配置

```text
AGENT_ENGINE_MODE=remote
AGENT_ENGINE_URL=http://<java-agent-host>:8192
AGENT_ENGINE_SECRET=<SHARED_SECRET>
AGENT_ENGINE_TIMEOUT=300000
```

说明：

- `AGENT_ENGINE_URL` 是 Java Agent 的基础地址，不要带 `/api/agents` 后缀。
- `AGENT_ENGINE_SECRET` 会通过 `X-Engine-Secret` 请求头发送给 Java。
- `AGENT_ENGINE_TIMEOUT` 控制普通请求超时，默认 `300000` 毫秒。
- SSE 流式任务另有 `AGENT_ENGINE_STREAM_MAX_MS`，默认 `7200000` 毫秒。

修改后需要重启 TS 后端。

### 5.2 网络注意事项

- TS 后端必须能访问 Java Agent 的 `8192` 端口。
- 如果 TS 后端运行在 Docker 容器内，而 Java Agent 运行在宿主机，`localhost`
  指向的是容器自身，应改为：

  ```text
  AGENT_ENGINE_URL=http://host.docker.internal:8192
  ```

- Linux Docker 中需确认 `host.docker.internal` 可解析，或直接使用 Docker 网络
  服务名、内网 IP 或反向代理域名。

### 5.3 验证

Java Agent：

```bash
curl http://<java-agent-host>:8192/ready
```

TS 后端：

```bash
curl http://localhost:21000/api/health
```

再从浏览器发起一次 Agent 任务，确认：

- 前端能收到 SSE 流式输出。
- Java 日志中出现对应任务。
- 需要的工具（如知识库检索）能被真实调用。

## 6. 可选外部服务

### 6.1 外部知识服务

```text
KNOWLEDGE_SERVICE_URL=http://<knowledge-service-host>:<port>
```

启用后：

- TS 会将部分知识服务请求代理到该地址。
- 本地文档恢复流程会跳过，避免与外部服务重复处理。
- 需要确保该服务与 TS 使用同一个业务数据面，或由服务自身保证数据一致性。

### 6.2 外部工具平台

```text
TOOL_PLATFORM_URL=http://<tool-platform-host>:<port>
CRON_TENANT_IDS=default-user
```

`CRON_TENANT_IDS` 用于指定工具平台轮询的租户，多个值用英文逗号分隔。

### 6.3 MinerU 远程 API

MinerU 不要求本地安装。当前代码支持将 MinerU 配置为远程模块：

```http
PUT /api/modules/mineru/config
Content-Type: application/json

{
  "mode": "remote",
  "remoteEndpoint": "https://<mineru-host>",
  "remoteProtocol": "mineru-rest"
}
```

配置后，系统会访问：

```text
<remoteEndpoint>/health
```

用于健康检查。确保远程 MinerU 服务：

- 可从 TS 后端网络访问。
- 支持 `/health`。
- 支持 MinerU REST 任务接口。
- 有足够的解析并发和超时时间。

## 7. Hub Worker 模式

如果该实例作为 `deepanalyze-hub` 的 Worker 运行，配置：

```text
DA_SERVER_URL=https://<hub-host>
DA_WORKER_ID=auto
DA_WORKER_TOKEN=<WORKER_TOKEN>
```

启用后：

- `runMode` 变为 `worker`。
- 注册 `/api/hub/*` 和 `/api/worker/*` 路由。
- 使用 Hub 下发的配置、市场和认证能力。

如果不设置 `DA_SERVER_URL`，实例以 `standalone` 模式运行。

## 8. 数据与持久化

### 8.1 数据目录

```text
DATA_DIR=data
```

该目录包含：

- 上传文档。
- 派生解析结果。
- 本地模型文件。
- 认证和恢复密钥。
- 运行日志。

容器部署时必须挂载持久卷，例如：

```yaml
volumes:
  - ./data:/app/data
```

### 8.2 PostgreSQL

必须使用支持 `pgvector` 的 PostgreSQL。`zhparser` 可选：

- 有 `zhparser`：中文全文检索使用中文分词。
- 无 `zhparser`：应用仍可启动，检索退化为默认分词。

升级或重建环境前，建议同时备份：

- PostgreSQL 逻辑库。
- `DATA_DIR`。

两者存在关联，恢复时必须成对恢复。

## 9. 部署检查清单

部署完成后按顺序检查：

1. **数据库**

   ```bash
   pg_isready -h <PG_HOST> -p <PG_PORT>
   ```

2. **TS 后端健康**

   ```bash
   curl http://localhost:21000/api/health
   ```

3. **前端页面**

   - 一体化模式：访问 `http://localhost:21000`。
   - 分离模式：访问 `http://localhost:3000`。

4. **模型配置**

   在设置页测试模型连接，或发起一次普通聊天。

5. **Agent 模式**

   - 本地模式：发起一次工具调用任务。
   - 远程模式：先检查 Java `/ready`，再发起 SSE 任务。

6. **知识库**

   创建知识库，上传小型文档，等待解析和索引完成，然后检索一个明确事实。

7. **模块状态**

   ```bash
   curl http://localhost:21000/api/modules/mineru
   ```

   如使用远程 MinerU，确认 `mode=remote` 且 `remoteEndpoint` 正确。

## 10. 常见问题

### 10.1 页面提示 Frontend not built

说明 `frontend/dist/index.html` 不存在。

处理：

```bash
cd frontend
npm install
npm run build
```

或回到项目根目录执行：

```bash
npm run build:all
```

### 10.2 直接 `npm run dev` 后配置未生效

当前 npm 脚本不会自动加载 `.env`。

处理方式：

- 使用 `python start.py --dev`。
- 或在启动前手动导出环境变量。
- 或使用进程管理器注入环境变量。

### 10.3 PostgreSQL 报 vector 扩展缺失

处理：

1. 确认数据库镜像或服务安装了 `pgvector`。
2. 确认账号有 `CREATE EXTENSION` 权限。
3. 云数据库需确认实例规格支持 `pgvector`。

### 10.4 中文检索效果差

通常是缺少 `zhparser`。

处理：

- 使用项目提供的 `config/pg-zhparser.Dockerfile` 构建数据库镜像。
- 或在已有 PostgreSQL 中安装 `zhparser`。

### 10.5 远程 Agent 不可达

依次检查：

1. `AGENT_ENGINE_MODE` 是否为 `remote`。
2. `AGENT_ENGINE_URL` 是否正确。
3. Java Agent 是否启动，`/ready` 是否可访问。
4. TS 后端所在容器是否能解析并访问 Java 地址。
5. `AGENT_ENGINE_SECRET` 是否与 Java 侧一致。

### 10.6 SSE 中断或刷新后无法恢复

检查反向代理：

- 关闭响应缓冲。
- 延长读写超时。
- 保留 HTTP/1.1 长连接。
- 不要切断 `/api/agents/run-stream`。

### 10.7 上传大文件失败

检查：

- 前端 Nginx 的 `client_max_body_size`。
- 后端上传限制。
- 反向代理或网关的请求体大小限制。
- 磁盘空间和 `DATA_DIR` 挂载。

## 11. 推荐部署方案

### 11.1 单机或小团队

推荐一体化部署：

```bash
npm run build:all
npm run start:prod
```

优点：

- 只暴露一个端口。
- 前后端同源，避免 CORS。
- 部署和证书配置简单。

### 11.2 需要独立扩缩容

推荐分离部署：

- 前端使用 Nginx 或 CDN。
- 后端独立部署，通过内网域名访问。
- PostgreSQL、Java Agent、工具服务分别独立管理。

### 11.3 生产环境建议

- 使用 HTTPS。
- PostgreSQL 和 Redis 不暴露公网。
- Java Agent 仅允许 TS 后端访问。
- `.env` 和模型密钥使用密钥管理系统或受控环境变量。
- 为 `DATA_DIR` 和 PostgreSQL 配置持久化与备份。
- 为后端配置进程守护和健康检查。
