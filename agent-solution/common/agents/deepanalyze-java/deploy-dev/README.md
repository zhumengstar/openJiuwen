# deepanalyze-java 开发分支 Docker 部署手册

> 适用对象：测试团队与联调环境运维人员。
>
> 目录分工：`deploy/` 是面向用户的版本部署手册；`deploy-dev/` 是面向开发者和测试团队的开发分支部署手册。两者独立维护，本目录的源码构建顺序和 `dev` 镜像标签不适用于用户版。
>
> 本手册按 EDPA 的独立部署方式编写，但**不使用版本发布件**。三个代码仓全部从开发分支源码构建：
>
> | 代码仓 | 分支 | 作用 |
> |---|---|---|
> | agent-core-java | `develop` | 模型客户端、Agent 执行与编排基座 |
> | agent-runtime-java | `develop` | A2A 服务入口、任务存储与运行时服务 |
> | agent-solution | `common` | core/runtime 扩展、deepanalyze-java 宿主与部署文件 |
>
> 三个分支都是移动目标。每次部署必须记录三仓 commit；镜像标签、测试报告和问题单也应携带这些 commit，不能只写“dev”或依赖版本号。

## 0. 从零开始：Linux 完整部署顺序

本节给出完整顺序，后文解释配置与排错。构建机和部署机为同一台 Linux 服务器时，依次执行即可。

### 0.1 前置条件

| 组件 | 要求 |
|---|---|
| 操作系统 | 64 位 Linux（amd64 或 arm64） |
| 构建工具 | Git、JDK 21、Maven 3.9.9+ |
| 容器工具 | Docker Engine 20.10+，当前用户可执行 `docker info` |
| 常用命令行工具 | `curl`、`vi`（或其他文本编辑器）、`coreutils`（提供 `install`） |
| 网络 | 可访问 GitCode、Maven 依赖仓、Python 包源和 Docker 镜像源 |
| 必需外部服务 | 大模型端点、Redis |
| 可选外部服务 | DA 前后端、共享 PostgreSQL、工具平台、知识服务、Skill Hub、沙箱、OTel Collector |

部署前检查：

```bash
git --version
java -version 2>&1
mvn -version
docker --version
docker info --format '{{.ServerVersion}} / {{.Architecture}}'
```

JDK 21 用于三仓源码构建；Docker 镜像内已自带 JRE，运行容器不依赖宿主机 Java。

### 0.2 拉取三个开发分支

在用于存放三个同级代码仓的工作目录执行：

```bash
git clone --branch develop --single-branch \
  https://gitcode.com/openJiuwen/agent-core-java.git
git clone --branch develop --single-branch \
  https://gitcode.com/openJiuwen/agent-runtime-java.git
git clone --branch common --single-branch \
  https://gitcode.com/openJiuwen/agent-solution.git

# 记录本次部署基线，测试结果与问题单必须附带这些输出
for repo in agent-core-java agent-runtime-java agent-solution; do
  git -C "$repo" log -1 --format='%H %cI %s'
done
```

已有代码仓时，不要用旧工作目录直接构建。先分别确认分支，再执行 `git pull --ff-only`，并重新记录 commit。

### 0.3 按依赖顺序构建 jar

仍在三个代码仓的父目录执行：

```bash
# 1. core develop：跳过测试编译与执行
mvn -f agent-core-java/pom.xml clean install -Dmaven.test.skip=true

# 2. runtime develop
mvn -f agent-runtime-java/pom.xml clean install -DskipTests

# 3. solution common：core 扩展
mvn -f agent-solution/common/agent-core-ext-java/pom.xml clean install -DskipTests

# 4. solution common：runtime 扩展
mvn -f agent-solution/common/agent-runtime-ext-java/pom.xml clean install -DskipTests

# 5. solution common：deepanalyze-java 可执行 jar
mvn -f agent-solution/common/agents/deepanalyze-java/pom.xml clean package -DskipTests
```

产物位置：

```text
agent-solution/common/agents/deepanalyze-java/engine/target/deepanalyze-engine-*-exec.jar
```

顺序不能颠倒，也不能用 Maven 仓中的旧构件代替前五步。第 1、2 步安装的是当前 core/runtime 开发源码，第 3、4 步安装的是当前 solution 扩展源码，第 5 步才能正确组装 DA 宿主。**不要通过命令行覆盖依赖版本号**；开发分支口径由源码分支和构建顺序保证。

### 0.4 构建 Docker 镜像

```bash
cd agent-solution/common/agents/deepanalyze-java

docker build -t deepanalyze-java:dev -f deploy-dev/Dockerfile .
```

Python 包下载较慢时，可显式指定镜像源：

```bash
docker build \
  --build-arg PIP_INDEX_URL=https://repo.huaweicloud.com/repository/pypi/simple \
  -t deepanalyze-java:dev \
  -f deploy-dev/Dockerfile .
```

构建上下文必须是 `common/agents/deepanalyze-java` 目录，不能只上传 Dockerfile 和 jar；镜像还需要该目录下的 `scenarios/`。

### 0.5 准备配置并启动

在 Docker 构建上下文之外创建仅部署人员可读的 `.env`（避免密钥随构建上下文发送给 Docker 守护进程）：

```bash
install -m 700 -d ~/.config/deepanalyze
install -m 600 /dev/null ~/.config/deepanalyze/.env
vi ~/.config/deepanalyze/.env
```

最小配置示例：

```dotenv
LLM_API_KEY=<模型接入密钥>
DA_MODEL_PROVIDER=openai
DA_MODEL_BASE_URL=https://<模型端点>
DA_MODEL_NAME=<模型名>

REDIS_HOST=<Redis 主机>
REDIS_PORT=6379
REDIS_PASSWORD=<Redis 密码，无密码则留空>

DEEPANALYZE_AUTH_ENABLED=true
DA_ENGINE_SECRET=<DA 后端与引擎之间的共享密钥>

DA_SKILLS_LOCAL_DIR=/app/data/skills/local
```

启动前逐项检查：所有尖括号占位符均已替换；模型密钥与引擎共享密钥非空；模型地址的路径形态符合所选 provider 的要求；Redis 能从容器网络访问。无密码 Redis 保留 `REDIS_PASSWORD=`，不要删除该行或填写占位文本。

启动：

```bash
docker volume create deepanalyze-data

docker run -d \
  --name deepanalyze-agent \
  --restart unless-stopped \
  -p 8192:8192 \
  --env-file ~/.config/deepanalyze/.env \
  -v deepanalyze-data:/app/data \
  deepanalyze-java:dev
```

本目录只管理 `deepanalyze-agent` 容器和 `deepanalyze-data` 数据卷，不创建或停止 Redis、PostgreSQL、DA 前后端、工具平台等外部服务。

**与 DA 前端（remote 模式）、平台仓一起部署时**，引擎要接平台、要与前端后端用同一份数据，上面的最小配置不够。
推荐直接用 `deploy/docker-compose.yml`（见 `deploy/README.md`“与 DA 前端、平台仓一起部署”）；坚持用本节的 `docker run` 时，
`.env` 再加下面几行，数据卷换成前端建的那个（缺省 `da-data`，不要另建 `deepanalyze-data`），并把容器接入平台的内部网络：

```dotenv
DA_TOOL_PLATFORM_URL=http://tool-platform-main:8080
DA_KNOWLEDGE_SERVICE_URL=http://tool-platform-knowledge:8082
DA_DATA_DIR=/app/data
DA_WORKSPACE_ROOT=/app/data/sessions
```

```bash
# --user 0:0：会话目录由前端后端以 root 建，镜像缺省的 da 用户写不进去（另一种做法见 2.2 节）
docker run -d --name deepanalyze-agent --restart unless-stopped -p 127.0.0.1:8192:8192 --user 0:0   --env-file ~/.config/deepanalyze/.env -v da-data:/app/data deepanalyze-java:dev
docker network connect da-platform-shared deepanalyze-agent   # 内部网络，只用它会连不上模型，所以另接
```

前端后端的 `AGENT_ENGINE_URL` 相应写 `http://deepanalyze-agent:8192`。不要用 `--network host` 再把平台地址写成 `127.0.0.1`：
平台的知识服务不向宿主发布端口，host 网络下够不着。

### 0.6 验证

```bash
docker ps --filter name=deepanalyze-agent
docker logs --tail 100 deepanalyze-agent
curl -fsS http://127.0.0.1:8192/.well-known/agent-card.json
curl -fsS http://127.0.0.1:8192/ready
```

预期：容器最终为 `healthy`，Agent Card 返回 JSON；`/ready` 返回组件就绪明细，任一启用组件未就绪时返回 503。启动期健康检查最长需要约 90 秒。

与 DA 前端、平台一起部署时，再看 `/ready` 的两项接线明细（只做提示、不影响就绪判定）：`toolServices` 里 `tool-platform`、
`knowledge-service` 都是 `up`；`dataDir` 是 `up`。不是的话启动日志里有 `deployment check ...` 的 WARN 写明原因。

## 1. 部署架构与责任边界

```text
DA 前端 / DA 后端 ──HTTP/SSE──▶ deepanalyze-agent(:8192)
                                      │
                                      ├──▶ 大模型端点
                                      ├──▶ Redis（任务状态/Todolist）
                                      ├──▶ 共享 PostgreSQL（可选数据面）
                                      ├──▶ 工具平台 / 知识服务（可选）
                                      ├──▶ Skill Hub / 沙箱 / OTel Collector（可选）
```

- 标准 A2A 入口：`POST /a2a`。
- Agent Card 与健康检查：`GET /.well-known/agent-card.json`。
- `/api/agents/**` 是 DA 后端专用适配端点，包含流式执行、重连、取消、回答、注入、状态查询、技能读面和 provider 探测。
- 仅启动本容器不会自动产生业务流量；完整 DA 用户旅程还需要 DA 前后端及其依赖。
- 对外提供适配端点前必须启用服务间认证，并用网络策略只放行 DA 后端网段。

## 2. 关键配置

### 2.1 必配项

| 配置 | 作用 | 缺失影响 |
|---|---|---|
| `LLM_API_KEY` | 模型密钥 | 模型调用失败 |
| `DA_MODEL_PROVIDER` / `DA_MODEL_BASE_URL` / `DA_MODEL_NAME` | 模型接入三要素 | 配置不完整时模型后端不可用 |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | Redis 连接 | 默认 Redis 持久化模式不可用 |
| `DEEPANALYZE_AUTH_ENABLED=true` + `DA_ENGINE_SECRET` | 服务间认证 | 对外暴露时不得缺失；启用而密钥为空会启动失败 |

Redis 主机必须填写**容器内可路由**的地址。容器中的 `localhost`/`127.0.0.1` 指向 DA 容器自身，不是宿主机或另一台服务器。

### 2.2 共享数据面与共享卷（按需）

```dotenv
DEEPANALYZE_DATA_PG_ENABLED=true
DA_PG_JDBC_URL=jdbc:postgresql://<主机>:<端口>/<库名>
DA_PG_USER=<用户名>
DA_PG_PASSWORD=<密码>

DA_DATA_DIR=/app/data
DA_WORKSPACE_ROOT=/app/data/sessions
```

- 启用 PG 数据面时，JDBC URL、用户名和密码必须完整，否则启动失败。
- 未配置 PG 时，技能读面返回 503，执行记录落账降级不阻断主流程；provider 探测不读 PG，由宿主 `deepanalyze.providers` 清单提供，未命中 id 返回 404。
- `DA_DATA_DIR` 就是 DA 前端后端的 `DATA_DIR`（引擎按 `{DA_DATA_DIR}/sessions/{会话}/media/{附件}/meta.json` 读对话附件），不要写成它下面的子目录；`DA_WORKSPACE_ROOT` 就是前端后端的 `DATA_DIR/sessions`（push_file 写在这里，前端后端从这里提供下载）。两项缺一个、或工作区不是 `DA_DATA_DIR/sessions` 时，启动日志有 `deployment check dataDir=...` 的 WARN。与 DA 前后端共用时，三侧挂载路径和文件属主必须一致。
- 镜像以非 root 用户 `da` 运行。共享卷由 root 创建或已有文件属主为 root 时，先由部署运维修正卷目录属主与权限，不要直接把密钥文件改成全员可读。可先查看镜像内 `da` 的 UID/GID：

  ```bash
  docker run --rm --entrypoint id deepanalyze-java:dev da
  ```

  对**仅供 DA 使用**的新命名卷，可用上一步输出的 UID/GID 初始化权限（替换 `<uid>:<gid>`）：

  ```bash
  docker run --rm --user root --entrypoint chown \
    -v deepanalyze-data:/app/data \
    deepanalyze-java:dev -R <uid>:<gid> /app/data
  ```

  与 DA 前后端共享的已有卷不能照搬该命令：先由三侧确认统一 UID/GID 和备份，再按共享约定修正，避免破坏其他服务的文件属主。

### 2.3 工具平台、知识服务与执行沙箱（按需）

```dotenv
DA_TOOL_PLATFORM_URL=http://<工具平台地址>
DA_KNOWLEDGE_SERVICE_URL=http://<知识服务地址>
JIUWENBOX_URL=http://<沙箱服务地址>:8321
```

- 工具平台或知识服务地址为空时，对应服务化工具不挂载，启动时打 WARN 并列出少了哪些工具；与 DA 前端、平台一起部署时两项都要配（见 0.5 节末）。
- 地址要写引擎容器里能解析、能连通的：引擎与平台都在 `da-platform-shared` 上时写服务名；`/ready` 的 `toolServices` 为 `unreachable` 说明没连通。
- 文件与命令类工具（read_file、write_file、edit_file、list_files、glob、grep、notebook_read、bash、powershell、
  tool_create、push_file、带文件路径的 push_content）的执行去处由沙箱开关和 `JIUWENBOX_URL` 一起决定：

  | 沙箱开关（`OPENJIUWEN_SERVICE_EXTERNAL_SANDBOX_ENABLED`） | `JIUWENBOX_URL` | 这些工具 | `/ready` 的 `sandbox` |
  |---|---|---|---|
  | `false`（缺省） | 不看 | 在引擎所在机器或容器的会话工作区执行 | `local` |
  | `true` | 已设 | 全部经沙箱执行，会话文件只在沙箱里一份 | `sandbox` |
  | `true` | 没设 | 不执行，回复“沙箱未配置”的提示，启动时打 WARN | `not_configured` |

  需要沙箱隔离时设 `OPENJIUWEN_SERVICE_EXTERNAL_SANDBOX_ENABLED=true` 并配置 `JIUWENBOX_URL`。经沙箱执行时，对话附件等放进会话目录的文件在工具执行前同步进沙箱，push_file 从沙箱取文件、
  暂存进本地 `output/` 供前端后端下载；技能目录仍在引擎本地读。
- 自配 MCP/OpenAPI 清单时，新工具名还须进入 `governance/actrule.yaml` 白名单；服务化 OpenAPI 工具优先使用 `openapi-da` 客户端形态。

### 2.4 Skill Hub

```dotenv
SKILLHUB_ENDPOINT=https://agentichub.openjiuwen.com
SKILLHUB_TOKEN=
SKILLHUB_AUTH_TYPE=bearer
SKILLHUB_RUNTIME_ACCESS_ENABLED=true
DA_SKILLS_LOCAL_DIR=/app/data/skills/local
```

- 官方公开技能可匿名访问；访问非公开技能时再配置令牌，令牌只经环境变量传入。官方中心的控制面与技能包下载使用不同域名，部署网络需同时放行 `agentichub.openjiuwen.com:443` 和 `openjiuwen-market.obs.ap-southeast-1.myhuaweicloud.com:443`。
- 自建中心使用系统令牌时，将 `SKILLHUB_AUTH_TYPE` 设为 `system-token`。
- 技能安装目录必须位于持久化卷，否则重建容器后技能丢失。
- 不能出网时设 `SKILLHUB_RUNTIME_ACCESS_ENABLED=false`，相关工具会明确报未配置。
- Java 不读取进程级 `HTTPS_PROXY`；确需代理时使用 `JAVA_TOOL_OPTIONS=-Dhttps.proxyHost=... -Dhttps.proxyPort=...`。
- 对接其他技能中心时，可实现 runtime 的 `SkillHubRuntimeProvider` SPI 并声明访问组件 Bean，ext 自动装配会让位，无需修改引擎。

### 2.5 插件

```dotenv
DEEPANALYZE_PLUGINS_ROOT=/app/data/plugins
DEEPANALYZE_PLUGINS_RUNTIME_EXECUTABLE=/usr/local/bin/node
DEEPANALYZE_PLUGINS_STARTUP_TIMEOUT_SECONDS=10
DEEPANALYZE_PLUGINS_TOOL_TIMEOUT_SECONDS=120
```

- `deepanalyze.plugins.root` 缺省为 `./plugins`；上面的环境变量是容器部署时的显式配置。每个直接子目录以 `plugin.json` 为清单，目录不存在时不加载插件。
- 启动时扫描一次，将技能安装到 `DA_SKILLS_LOCAL_DIR`，并在 `deepanalyze.subagents.enabled=true` 时注册子 Agent；新增、删除或修改插件后必须重启容器，运行期不监听目录变化。
- 数据库已有同名技能（含停用行）时保留数据库生命周期，插件文件不会使停用技能复活。
- `tools: [{file: "tools/my-tool.js"}]` 声明的模块由受控 Node/Bun 宿主加载。模块以 default 或命名 `tool` 导出名称、描述、可选输入 schema 和 `execute(input)`；有效工具进入主 Agent 与 per-Task Agent，单个工具失败不影响其他工具。
- 镜像携带 Node 22，不安装 npm 或插件依赖。只执行清单明确声明的 JS 模块，不执行附带的 shell 文件；TS 模块需要显式配置支持 TS 的运行时。JS 模块与宿主进程同用户运行，只能部署可信插件。

### 2.6 时长与并发

| 配置 | 缺省 | 部署约束 |
|---|---:|---|
| `DA_RUN_TIMEOUT_SECONDS` | 1920 秒 | 单轮运行上限；到点返回失败，不返回空成功 |
| `DA_SSE_REQUEST_TIMEOUT` | 33 分钟 | 不短于单轮上限加 60 秒；前端后端空闲超时应小于它 |
| `DA_SSE_MAX_STREAMS` | 128 | 同时推送的 SSE 条数上限 |

SSE 心跳间隔为 15 秒。前置代理或网关的读取超时、异步超时必须大于心跳间隔，并覆盖业务需要的长连接时长。DA 后端的 `AGENT_ENGINE_TIMEOUT` 必须小于引擎的 `DA_SSE_REQUEST_TIMEOUT`，避免后端先断开导致失败结果无法回传。

## 3. 更新开发分支并重新部署

先回到三个同级代码仓的父目录，更新分支并记录新的完整 commit：

```bash
git -C agent-core-java checkout develop
git -C agent-core-java pull --ff-only
git -C agent-runtime-java checkout develop
git -C agent-runtime-java pull --ff-only
git -C agent-solution checkout common
git -C agent-solution pull --ff-only

for repo in agent-core-java agent-runtime-java agent-solution; do
  git -C "$repo" log -1 --format='%H %cI %s'
done
```

随后按 0.3 的五条命令重新执行完整 `clean` 构建，再构建新镜像：

```bash
cd agent-solution/common/agents/deepanalyze-java
docker build -t deepanalyze-java:dev -f deploy-dev/Dockerfile .
```

**只有 Maven 和镜像构建全部成功后，才替换旧容器。** 任一步失败都停止本次更新，不要执行下面的停止/删除命令，旧容器可继续服务。

```bash
docker stop deepanalyze-agent
docker rm deepanalyze-agent

docker run -d \
  --name deepanalyze-agent \
  --restart unless-stopped \
  -p 8192:8192 \
  --env-file ~/.config/deepanalyze/.env \
  -v deepanalyze-data:/app/data \
  deepanalyze-java:dev
```

`deepanalyze-data` 卷默认保留，不随 DA 容器删除。若需要同时升级多个环境或保留回滚能力，建议使用 `deepanalyze-java:dev-<solution-commit>` 标签并保留上一镜像；新容器启动失败时，先查看日志，再用上一镜像标签执行同一条 `docker run`。无论采用哪种标签，部署记录都要绑定三仓完整 commit，不能只凭 `:dev` 判断实际源码。

## 4. 停止、重启与清理

仅停止服务、保留容器及其配置：

```bash
docker stop deepanalyze-agent
```

重新启动同一个容器：

```bash
docker start deepanalyze-agent
```

确认不再需要该容器后才删除：

```bash
docker rm deepanalyze-agent
```

删除容器不删除数据卷，也不触碰 Redis、PostgreSQL 和其他团队的服务。若还要再次创建同名容器，必须先确认旧容器已停止并删除；若只是恢复服务，使用 `docker start`，不要重复 `docker run`。

删除 `deepanalyze-data` 会丢失会话工作区与已安装技能，不属于日常停止操作；必须先备份并由部署负责人确认后另行执行。

## 5. 部署风险与排错

### 5.1 编译提示缺包、找不到符号或 API 签名不一致

通常是漏构建 core/runtime、漏构建 solution 扩展，或使用了旧 Maven 构件。回到 0.3，从第 1 步开始按顺序执行，且每条都保留 `clean`。不要通过修改依赖版本号绕过。

### 5.2 core 在测试源码编译阶段失败

使用本手册第 1 步的 `-Dmaven.test.skip=true`。它与 `-DskipTests` 不同：前者同时跳过测试源码编译和测试执行，后者只跳过执行。

### 5.3 Docker 拉取基础镜像失败

检查 Docker 守护进程的代理、镜像仓配置和内网镜像同步状态。Maven 能下载依赖不代表 Docker 守护进程也能访问 Docker Hub；命令行代理设置不一定会传给 Docker 守护进程。基础镜像为 `eclipse-temurin:21-jre-jammy` 和 `python:3.11-slim`，amd64/arm64 都要与实际服务器架构一致。

### 5.4 pip 安装 pandas/openpyxl 超时

按 0.4 使用 `PIP_INDEX_URL` 指定可访问的包源后重新构建，不要在容器启动后临时安装。

### 5.5 容器反复重启或长期不是 healthy

依次检查：

```bash
docker logs --tail 200 deepanalyze-agent
docker inspect deepanalyze-agent --format '{{.State.Health.Status}}'
docker exec deepanalyze-agent python3 -c \
  "import urllib.request; print(urllib.request.urlopen('http://127.0.0.1:8192/.well-known/agent-card.json', timeout=3).status)"
```

重点检查模型三要素、Redis 地址与密码、认证开关与共享密钥、PG 配置完整性、卷目录权限。API Key 错误通常表现为业务调用失败，不应误判为容器未启动。

### 5.6 conversationId 与 Redis 多实例隔离

- runtime 会话直接以 conversationId 构造，不做租户隔离。多租户共用 DA 实例时，调用方必须保证 conversationId 全局唯一，建议携带租户前缀。
- runtime 的 A2A TaskStore 使用固定键前缀。多实例共用 Redis 时，必须按 `openjiuwen.service.middleware.redis.default.database` 分库或使用独立 Redis，避免共享键空间。

### 5.7 DA 重连返回 404

默认启用重放属主绑定：DA 后端转发重连请求时必须携带任务创建时的 sessionId（`X-Da-Session-Id` header 或 query），缺失或不匹配会按 404 拒绝。`deepanalyze.compat.require-session-binding=false` 只允许用于转发链未就位的过渡期，不能作为长期部署配置。

## 6. 配置索引

完整配置与默认值以 `engine/src/main/resources/application.yml` 为准；设计说明见 `technical-af-docs/develop/03-architecture/L2-Low-Level-Design/deepanalyze/`。分支源码、部署手册和实际镜像必须对应同一次部署基线。

部署前重点核对这些开关：

- `deepanalyze.prompt-assembly.compression.enabled`：压缩提示词装配线，默认关闭；关闭时使用 core 原生 preset。
- `deepanalyze.prompt-assembly.system-prompt.enabled`：系统提示词装配线，默认关闭。
- `deepanalyze.workflow.enabled`：编排六件总开关，默认开启，对齐原版 DA 的默认可用行为；需要关闭时添加启动参数 `--deepanalyze.workflow.enabled=false`，六件工具将不再挂载。
- `openjiuwen.service.middleware.skillhub.runtime-access.enabled`：Skill Hub 运行期访问开关，对应 `SKILLHUB_RUNTIME_ACCESS_ENABLED`。
- `openjiuwen.service.middleware.checkpointer.type=redis`：Todolist 与 A2A TaskStore 的 Redis 持久化配置。
- `deepanalyze.mcps`：MCP/OpenAPI 外部工具清单。配置会在启动期建立连接，服务不可达会导致启动失败；工具名还须进入 governance 白名单。
