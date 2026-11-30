# DeepAnalyze remote 模式一键部署

本目录提供 DeepAnalyze remote 模式的 Docker 一键部署方案。方案面向单机 Linux 服务器，包含 TS 前后端、Java remote agent、工具平台主服务、知识服务和可选的 `deepanalyze-hub`。

## 1. 部署形态

### core 模式

```text
Browser
  │ :21000
  ▼
DeepAnalyze TS frontend + backend
  ├── http://agent:8192               Java remote agent
  ├── http://tool-main:8080           工具平台主服务
  ├── http://tool-knowledge:8082      知识服务
  ├── PostgreSQL                      core 业务逻辑库
  └── Redis                           Java 运行时与任务状态

Java remote agent
  ├── PostgreSQL
  ├── Redis
  └── OpenAI-compatible LLM API

tool-main / tool-knowledge
  ├── PostgreSQL
  └── shared data volume
```

core 模式适合社区默认安装、单租户试用和不想引入 Hub 的场景。

### hub 模式

hub 模式在 core 之上启动 `deepanalyze-hub`，并使用独立逻辑库和独立数据卷：

```text
Browser
  ├── :21000 DeepAnalyze
  └── :22000 deepanalyze-hub

deepanalyze-hub
  └── PostgreSQL logical database: deepanalyze_hub
```

Hub 首次启动时仍为 `DA_AUTH_MODE=none`。完成 Hub 初始化、拿到 Worker Token 后，再编辑 `.env` 将 DeepAnalyze 切换到 Hub 认证：

```text
DA_AUTH_MODE=hub
DA_HUB_URL=http://<public-host>:22000
DA_HUB_WORKER_TOKEN=<hub-issued-worker-token>
DA_SERVER_URL=http://<public-host>:21000
DA_WORKER_TOKEN=<worker-registration-token>
```

然后执行 `./install.sh restart`。`DA_HUB_URL` 必须是浏览器可访问地址，不能填 Docker 内部地址。如果外部访问是 HTTP 而非 HTTPS，需要设置 `DA_SSO_ALLOW_HTTP=1`。切到 `hub` 后 Agent 调平台工具会得到 401，见第 7 节“已知边界”。

## 2. 前置条件

- Linux x86_64 服务器，Docker Engine 24+ 与 Docker Compose v2（插件版 `docker compose` 或独立版 `docker-compose` 均可）。ARM64 可尝试运行，但部分 Python 原生包和模型依赖未完成完整验证。
- 源码仓库放在同一个父目录。工具平台主服务（tool-main）和知识服务（tool-knowledge）的源码在 agent-solution 仓的 `common/agents/deepanalyze-java/DeepAnalyze`，与 Java Agent 来自同一个提交，不再单独准备工具平台仓：

```text
<parent>/
  deep-analyze/
  agent-solution/
  tools/
    agent-core-java/       # dev 模式构建 Java Agent 时用
    agent-runtime-java/    # dev 模式构建 Java Agent 时用
```

- dev 模式（缺省）要在本机构建 Java Agent：需要 Maven 和 JDK 17，`tools/` 下的 agent-core-java、agent-runtime-java 要检出与 agent-solution 配套的提交（agent-solution 依赖的 0.1.17、0.1.4 是开发分支上的版本，代码随分支变化）。目录不同可在 `.env` 里改 `AGENT_SOURCE`、`CORE_SOURCE`、`RUNTIME_SOURCE`。
- 嵌入服务不在本编排内：宿主机上要有一个嵌入服务（缺省 `172.17.0.1:11435`，提供 `/health` 和 OpenAI 兼容的 `/v1/embeddings`），或者在设置页配置远端嵌入模型。两者都没有时检索退回 hash 向量，`./install.sh doctor` 会给出告警。
- 至少 20 GB 空闲磁盘；知识服务镜像通常为 6-8 GB，首次构建可能需要 30-60 分钟。
- 服务器能访问 Maven、npm、pip、Debian、Hugging Face 和基础镜像源。国内网络建议配置 `.env` 中的镜像与代理参数。知识服务镜像缺省用 Dockerfile 里的国内源（`DEBIAN_MIRROR`、`PIP_INDEX_URL`、`TORCH_INDEX_URL` 留空即可），要走官方源时显式填写官方地址。
- Java 侧模型配置必须在启动前完成。当前 Java 实现在启动时读取 `LLM_API_KEY`、`DA_MODEL_BASE_URL`、`DA_MODEL_NAME`，后续修改需要重启 Java 容器。

## 3. 一键安装

先创建本地环境文件，并填写 Java Agent 必需的模型配置：

```bash
cd deep-analyze/community/DeepAnalyze/deploy/remote
cp .env.example .env
chmod 600 .env
chmod +x install.sh  # if the checkout does not preserve the executable bit
```

编辑 `.env`，至少替换以下占位值：

```text
DA_MODEL_PROVIDER=openai
DA_MODEL_BASE_URL=https://<your-openai-compatible-endpoint>/v1
DA_MODEL_NAME=<model-name>
LLM_API_KEY=<api-key>
```

模型配置填写完成后再启动安装：

```bash
# core 模式
./install.sh

# core + deepanalyze-hub
./install.sh --profile hub

# 另带 SearXNG 作为 web_search 的搜索后端（不带又没配 Serper、MiniMax 时，只能退到 DuckDuckGo、Bing、百度，常常全部失败）
./install.sh --with-searxng
```

`--with-searxng` 会记进 `.env`（`DEEPANALYZE_WITH_SEARXNG=1`），之后的 start、upgrade 沿用；`SEARXNG_URL` 为空时自动设为 `http://searxng:8080`。`searxng/settings.yml` 在镜像缺省引擎之外打开了 bing、baidu、sogou、360search；这些引擎能否访问取决于服务器网络，都不通时要配出网代理。

MinerU（PDF、Word、PPT、图片解析）：`--with-mineru` 同时构建并启动本地 MinerU，`.env` 里的 `MINERU_ENABLED` 随之设为 `true`；不带时设为 `false`，PDF 等文档入不了库（以错误落库并写明原因），md、txt、表格、录音不受影响。工具平台在设置页保存 MinerU 配置之前按这两项取值；不设时会退到 MinerU 公共服务，文档会发到外网，所以脚本总会写明。使用外部 MinerU 时把 `MINERU_API_URL` 改成它的地址并设 `MINERU_ENABLED=true`。

MinerU 多卡与多进程（MinerU 3.0 起的 `mineru-router`：一个地址后面挂多个工作进程，接口不变，工具平台不用改地址）：

| 场景 | `.env` 怎么写 | 说明 |
| --- | --- | --- |
| NPU 多卡 | `MINERU_DEVICE=npu`、`MINERU_IMAGE=da/mineru:3.4.5-npu`、`MINERU_NPU_DEVICES=4,5,6,7` | 写宿主机上的卡号，用几张写几张。`install.sh` 只把这几张卡（`/dev/davinci*`）和驱动设备映射进 MinerU 容器，生成 `docker-compose.mineru-npu.yml` 叠在编排上；容器里一张卡起一个工作进程 |
| CPU | `MINERU_DEVICE=cpu`、`MINERU_CPU_WORKERS=N` | 起 N 个 CPU 工作进程，每个分到 `MINERU_CPUS / N` 个线程；N 按机器实测定，一般每进程 4～8 核 |
| 每进程并发 | `MINERU_WORKER_CONCURRENCY=1` | 写进 `MINERU_API_MAX_CONCURRENT_REQUESTS`；不设是 MinerU 缺省 3，pipeline 后端 1～2 更稳 |

资源：每个 NPU 工作进程约占 6 GB 内存、2 个 CPU，按卡数调大 `MINERU_MEM`、`MINERU_CPUS`（不够时 `install.sh` 会告警）。
入库作业并发由 `KNOWLEDGE_QUEUE_CONCURRENCY` 决定（`.env` 缺省 5，写了值就按值用），多个工作进程时设成工作进程数的 2 倍左右，
例如 8 张卡设 16，否则同时只有 5 份文档在解析、卡用不满。
改完重跑 `./install.sh start --with-mineru`（或 `install`）生效。知识服务会按 MinerU `/health` 报的并发上限自动限流、把大 PDF 分段
并行提交；相关参数（`KNOWLEDGE_MINERU_MAX_INFLIGHT`、`KNOWLEDGE_MINERU_SEGMENT_PAGES`、
`KNOWLEDGE_MINERU_INLINE_IMAGES`、`JOB_TIMEOUT_PDF_MS`）见 `.env.example`，一般不用改。
PDF 缺省按页分流：有文字层、没有表格与大图的页直接取文字层，只把表格、扫描件、大图页交 MinerU，招标文件一类资料
交 MinerU 的页约少一半；要整份交 MinerU（例如对比解析结果）时设 `KNOWLEDGE_PDF_TEXT_PAGES=off`。

首次运行会执行：

1. 复制 `.env.example` 为 `.env`，并将权限设为 `0600`。
2. 自动生成 PostgreSQL、Redis、JWT、数据加密和服务间认证密钥。
3. 检查 Docker、Compose、源码目录、磁盘、端口和 Compose 配置。
4. 依次 Maven 构建 agent-core-java、agent-runtime-java 和 agent-solution 的 Java Agent（需要本机 Maven 与 JDK 17）。
5. 构建 PostgreSQL、TS、Java agent、tool-main、tool-knowledge 镜像；hub 模式额外构建 Hub。
6. 启动 PostgreSQL；业务库还是空库时先建表（执行 TS 的数据库迁移），再校验库结构。已有数据的库不会在这里迁移。
7. 启动其余容器并等待健康检查通过。
8. 执行 doctor：校验 TS、Java 和工具服务是否连接同一个业务库、是否看到同一份共享数据，Java Agent 是否挂上了 tool-main 与 tool-knowledge 的工具，Hub 是否使用独立库。

不要将 `.env`、`backups/` 或任何 API key 提交到仓库。

## 4. 生命周期命令

```bash
./install.sh status
./install.sh logs [service]
./install.sh doctor
./install.sh restart
./install.sh stop
./install.sh start

./install.sh backup
./install.sh restore backups/<timestamp> --confirm
./install.sh upgrade

./install.sh uninstall
./install.sh uninstall --purge-data --yes
```

`--skip-build` 使用本地已有镜像启动。`--env-file <path>` 可以使用独立环境文件。多套栈共存时，必须修改：

```text
COMPOSE_PROJECT_NAME
DEEPANALYZE_PORT
HUB_PORT
DATA_VOLUME_NAME
POSTGRES_VOLUME_NAME
REDIS_VOLUME_NAME
HUB_VOLUME_NAME
REDIS_DATABASE
```

## 5. 推荐部署方案

### 试用与演示

| 项目 | 建议 |
| --- | --- |
| CPU | 4 vCPU |
| 内存 | 16 GB |
| 磁盘 | 100 GB SSD |
| 预期并发 | 5-10 个流式 Agent 任务 |
| 知识解析 | 实体抽取缺省关闭；需要 graph_build 与报告页关系图时设 `KNOWLEDGE_ENTITY_EXTRACTION=on`，每份文档入库多一次大模型调用。必要时使用远端 docling/MinerU |

### 单机生产

| 项目 | 建议 |
| --- | --- |
| CPU | 8 vCPU 或以上 |
| 内存 | 32 GB 或以上 |
| 磁盘 | 200 GB SSD，备份另需空间 |
| 预期并发 | 以 16 个流式 Agent 任务作为验收目标 |
| 数据库 | 单机可用内置 PostgreSQL；多实例建议外部托管 PostgreSQL |
| 代理 | 公网入口建议使用 Nginx/云 LB 终止 TLS，并透传 SSE |

内置资源默认值：

| 服务 | CPU | 内存 |
| --- | ---: | ---: |
| PostgreSQL | 2 | 4 GB |
| Redis | 1 | 1 GB |
| DeepAnalyze TS | 2 | 4 GB |
| Java agent | 4 | 8 GB |
| tool-main | 1 | 1 GB |
| tool-knowledge | 4 | 12 GB |
| Hub | 1 | 2 GB |

上述是单机初值，不是硬性限制。生产环境应结合实际压测调整。

## 6. 并发性能基线

默认并发参数：

```text
Java remote invocation max concurrency = 16
Java remote invocation queue size = 256
Java remote invocation queue timeout = 30s
Java compat max concurrent tasks = 64
Knowledge queue concurrency = 5
TS PostgreSQL pool max = 20
Tool service PostgreSQL pool max = 40
Hub PostgreSQL pool size = 10
PostgreSQL max connections = 200
```

推荐验收基线：

```text
16 concurrent streaming Agent tasks
error rate < 1%
10-minute soak with no lost SSE connections
agent admission p95 < 500ms
Java CPU < 70%
Java memory < 70%
TS CPU < 70%
tool-knowledge memory < 70%
PostgreSQL active connections < 100
Redis p95 latency < 5ms
```

这些指标是部署验收门槛，当前文档不声明它们为已测 SLO。压测应包含知识库检索、文档解析队列和流式对话三类路径。文档解析吞吐受 CPU、OCR/ASR 模型、docling/MinerU 远端能力和网络影响，通常不能和普通 API 并发直接比较。

## 7. 安全边界

- 只有 DeepAnalyze 和 Hub 发布宿主机端口；Java、工具服务、PostgreSQL、Redis 只在 Docker 网络内通信。
- `deepanalyze-internal` 是 `internal: true` 网络，数据库和 Redis 不直接出外网。
- TS 与 Java 使用同一 `AGENT_ENGINE_SECRET` / `DA_ENGINE_SECRET`，安装脚本会强制保持一致。
- Java 服务间认证默认开启：`DEEPANALYZE_AUTH_ENABLED=true`。
- Hub 使用独立数据库、独立角色和独立数据卷。
- 应用容器启用 `no-new-privileges:true`。
- Docker JSON 日志默认轮转为 `50m * 5`。
- `.env` 和备份目录不进入 Git。
- 生产公网部署必须在入口启用 HTTPS，不建议直接暴露 HTTP。
- 如果使用反向代理，必须禁用响应缓冲并支持长连接，否则 SSE 会被延迟或截断。

### 已知边界

- `DA_AUTH_MODE=hub` 或 `local` 时，工具组服务和知识服务的 `/v1/tools/*` 要求凭据（`local` 只认 Bearer 令牌，`hub` 认 Bearer 令牌或登录 cookie），Java Agent 调用它们时不带这些凭据，模型调用 web_search、graph_build、reprocess_document 等平台工具会得到 401。`DA_AUTH_MODE=none`（缺省）不受影响，目前没有现成的配置项能补上这些凭据。

- tool-main 和 tool-knowledge 以 root 运行，这是共享数据卷权限兼容性的既有设计；接入不受信调用方前需要引入沙箱和文件所有权治理。
- tool-knowledge 镜像包含 Python 推理依赖和模型权重，体积与构建时间明显大于常规 Web 服务。
- 当前 tool service PostgreSQL 连接池上限为 40，没有环境变量覆盖；扩容前需要同步评估 PostgreSQL `max_connections`。
- Hub 首次引导、管理员创建和 Worker Token 获取是手动流程，脚本不自动生成不可逆凭据。
- 外部 PostgreSQL/Redis 可以替换内置服务，但需要自行管理备份、TLS、网络 ACL 和连接池总量；本脚本 doctor 不会检查外部数据库实例配置。

## 8. 备份与恢复

`./install.sh backup` 输出：

```text
backups/<timestamp>/
  core.sql              core 业务库 SQL dump
  hub.sql               hub 逻辑库 SQL dump（hub 模式）
  data.tar.gz           DeepAnalyze/Java/工具共享数据卷
  hub-data.tar.gz       Hub 数据卷（hub 模式）
  env.txt               环境文件副本，包含敏感信息
```

恢复：

```bash
./install.sh restore backups/<timestamp> --confirm
```

恢复会先停应用容器、重建逻辑库、覆盖数据卷，再启动并执行健康检查。恢复前应确认备份目录权限为 `0700`，并确保备份存储不在同一块系统盘上。

建议策略：

- 每日全量备份，重要变更前手动备份。
- 备份至少保留 7 天，生产环境建议异地或对象存储保留 30 天。
- 每季度至少演练一次恢复。

## 9. 升级与回滚

`./install.sh upgrade` 目前不自动执行，会直接提示改走下面的手动步骤。`backup` / `restore` 只在 release 模式（`DA_DEPLOY_MODE=release`，镜像按 digest 固定）下可用。

dev 模式升级：

```bash
# deep-analyze 与 agent-solution 两个仓都更新到要部署的提交
git pull --ff-only
cd community/DeepAnalyze/deploy/remote
./install.sh install
```

`install` 会重新构建镜像并启动。库结构有新的迁移时，启动前的库结构校验会失败并停下，此时执行：

```bash
./install.sh migrate --confirm   # 先停掉所有写入方，再执行迁移并校验
./install.sh start
```

回滚：

1. 停止当前栈：`./install.sh stop`。
2. 切回旧代码提交。
3. 使用旧镜像执行 `./install.sh start --skip-build`。
4. 如需数据回滚，使用升级前备份执行 `restore --confirm`。

数据库结构由应用迁移管理。跨多个版本回滚前，必须先确认应用是否支持降级迁移。

## 10. 常见问题

### 图谱没有实体关系

graph_build 只返回文档节点、没有边时：确认 `KNOWLEDGE_ENTITY_EXTRACTION=on`，抽取所用的模型可用（摘要模型，没有单独配置时用主模型），然后对已入库的文档重新处理。实体抽取关闭期间入库的文档不会自动补抽。

### 联网检索不可用

web_search 连续失败时：用 `./install.sh --with-searxng` 部署 SearXNG；服务器只能经代理出网时，在 `.env` 配 `HTTP_PROXY` / `HTTPS_PROXY`，并在 `searxng/settings.yml` 的 `outgoing.proxies` 里配置。`./install.sh doctor` 会检查 searxng 是否健康。

### 端口被占用

修改 `.env` 中 `DEEPANALYZE_PORT` 或 `HUB_PORT`，再执行 `./install.sh restart`。

### Java 构建失败

确认 `tools/` 下 agent-core-java、agent-runtime-java 检出的提交与 agent-solution 配套。脚本（`java-build.mjs`）依次执行：

```bash
mvn -Dmaven.test.skip=true clean install                                  # agent-core-java
mvn -Dmaven.test.skip=true clean install                                  # agent-runtime-java
mvn -Dmaven.test.skip=true -N install                                     # agent-solution 根 pom
mvn -Dmaven.test.skip=true -f common/agent-core-ext-java/pom.xml clean install
mvn -Dmaven.test.skip=true -f common/agent-runtime-ext-java/pom.xml clean install
mvn -Dmaven.test.skip=true -f common/agents/deepanalyze-java/pom.xml clean package
```

本机需要 Maven 与 JDK 17。`DA_MAVEN_REPO` 指定本地仓库目录，`DA_MAVEN_OFFLINE=1` 离线构建，`MAVEN_CMD` 指定 mvn 可执行文件。

### 知识服务镜像过大或构建超时

配置 `DEBIAN_MIRROR`、`PIP_INDEX`、`HTTP_PROXY`、`HTTPS_PROXY`。不需要 PaddleOCR 时设置 `INSTALL_PADDLEOCR=0`。如果不需要内置浏览器自动化，可设置 `INSTALL_PLAYWRIGHT_BROWSERS=false`。

### 中文全文检索无结果

内置 PostgreSQL 镜像安装 pgvector 与 zhparser。使用外部 PostgreSQL 时必须自行安装扩展，否则中文全文检索可能静默返回 0 行。

### 文件上传后工具服务看不到文件

DeepAnalyze、Java、tool-main、tool-knowledge 必须挂载同一个 `deepanalyze-data` 卷到 `/app/data`。tool-main、tool-knowledge 都是读写挂载（tool-main 的 db_query 要写会话工作区里的 SQLite 文件）。Java Agent 的会话工作区是 `/app/data/sessions`（`DA_WORKSPACE_ROOT`），与 TS 后端的 `DATA_DIR/sessions` 是同一处，并以 root 运行才能写入 TS 后端创建的会话目录。执行 `./install.sh doctor` 检查：它在 TS 容器里写一个标记文件，再从另外三个容器读回，并检查 Java Agent 能否写入 TS 创建的会话目录。

### SSE 输出中断或被一次性输出

反向代理必须关闭缓冲，保持读超时大于任务时长，且不要压缩 `text/event-stream`。Nginx 参考：

```nginx
proxy_buffering off;
proxy_read_timeout 3600s;
proxy_set_header Connection "";
```

### Hub 登录后回调异常

确认 `DA_HUB_URL` 是浏览器可访问地址。HTTP 环境设置 `DA_SSO_ALLOW_HTTP=1`，生产环境使用 HTTPS。

### 数据库连接数不足

计算 TS pool、Java pool、tool services 40 连接、Hub pool 和运维预留的总量，再调整 `POSTGRES_MAX_CONNECTIONS`。不要只调大应用侧连接池。

## 11. 生产运维补充建议

- 镜像版本：生产环境不要长期使用 `:local`。构建时建议把镜像 tag 改成 Git commit 或版本号，并在 `.env` 中固定；`upgrade` 会自动给旧镜像追加 `rollback-<timestamp>` tag。
- 监控：当前服务未统一暴露 Prometheus metrics。过渡期可用 `docker stats`、cAdvisor、主机 CPU/内存/磁盘告警和日志关键字告警；后续应补齐服务级 metrics 与 trace。
- 告警阈值：容器重启、健康检查失败、磁盘使用率超过 80%、Java/TS 内存超过 70%、PostgreSQL 连接数超过 100、SSE 5xx 错误率超过 1%。
- 日志：容器日志已轮转，但建议集中采集到 Loki/ELK，并按 `compose_project`、`service`、`tenant` 建索引。
- 密钥轮换：`AGENT_ENGINE_SECRET`、JWT secret、数据库密码和 LLM key 应纳入定期轮换；轮换后需重启相关服务。
- 外部数据库：当前一键脚本默认内置 PostgreSQL/Redis。如需外部实例，需要复制并修改 Compose，同时自行保障 TLS、网络 ACL、pgvector/zhparser、备份和高可用。
