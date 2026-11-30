# smart-research 指定版本适配交付包（纯 jar 形态）

> **形态**：纯后端 jar SDK —— **不交付容器、不交付前端、不内置认证**；保留 MCP（两进程）。
> **交付线**：分支 `release/1.0.x-lite`。
> **⚠️ 本目录独立于 `tools/deploy/delivery/`**：后者是 `release/1.0.x` 的 **A+2 容器交付包**（交付包内置构建产物、客户侧 `docker compose build`），是**另一个交付对象**。两套不要互相改动。

> **📚 完整交付文档在 [`doc/specified-version-adaptation/`](../../doc/specified-version-adaptation/)**：
> [交付清单](../../doc/specified-version-adaptation/delivery-manifest.md) · [部署形态](../../doc/specified-version-adaptation/deployment-topology.md) · [依赖资源](../../doc/specified-version-adaptation/dependencies.md) · [三方件清单](../../doc/specified-version-adaptation/third-party-components.md) · [可提供的 API 清单](../../doc/specified-version-adaptation/api-reference.md)
> 本 README 是**快速上手**，细节以上述文档为准。

---

## 一、交付物清单

| # | 文件 | 说明 |
|---|---|---|
| 1 | `lib/lead-agent-<ver>.jar` | 主进程：受理 + 编排 + 写作引擎 + 模型网关 + 检索注入 |
| 2 | `lib/fin-mcp-server-<ver>.jar` | 检索能力聚合进程 |
| 3 | `schema.sql` | 建表脚本（**22 张表**，幂等；⚠️ 当前为 MySQL 语法，GaussDB 形态待确认） |
| 4 | `.env.example` | 环境变量模板，复制为 `.env` 填真值 |
| 5 | `seed/` | **内置资产**：自由写作智能体定义 + 依赖技能包 + 模板快照（见 §4.5） |
| 6 | `start-lead.sh` / `start-mcp.sh` | 启动脚本（参考示例，可替换为 systemd 等） |
| 7 | （不在本包内） | **五份交付文档**（交付清单 / 部署形态 / 依赖资源 / 三方件清单 / API 清单）——见仓库 [`doc/specified-version-adaptation/`](../../doc/specified-version-adaptation/)，交付打包时一并附上 |
| 8 | `README.md` | 本文件 |

**jar 由我方构建后放入 `lib/`**（`lib/` 与 `.env` 不入库，见 `.gitignore`）。

---

## 二、部署形态：两个进程

| 进程 | 默认端口 | 职责 |
|---|---|---|
| `lead-agent.jar` | 8080 | 受理 + 编排 + 写作引擎 + 模型网关 + 检索注入（**不托管前端静态资源**） |
| `fin-mcp-server.jar` | 8085 | 检索能力聚合：`/mcp/petal`、`/mcp/bochai`、`/mcp/smartnet` + `GET /sources` 源目录 |

两进程间为**本地回环 HTTP**（Streamable HTTP），**无需额外网络放行**。可同机部署；跨机则把 `MCP_SEARCH_BASE_URL` 指向 `fin-mcp-server` 的可达地址。

---

## 三、前置条件

| 项 | 要求 |
|---|---|
| JDK | **17**（平台基线，Spring Boot 4 硬要求；版本白名单已确认允许） |
| 数据库 | **GaussDB** —— ⚠️ **形态待客户确认**（openGauss 内核 / for MySQL / `sql_compatibility` 取值），直接影响 SQL 方言改造量。详见 [`doc/dependencies.md`](../../doc/specified-version-adaptation/dependencies.md) §5 |
| Redis | 会话 checkpointer 用（`REDIS_URL`） |
| 对象存储 | S3 兼容（MinIO 等），存 Skill 压缩包与导出产物 |
| LLM 服务 | OpenAI 兼容协议的模型服务（`API_KEY` / `API_BASE` / `MODEL_NAME`） |
| 认证 | **由客户提供**（我方不内置账号体系）⇒ 客户须以约定方式传入可信的「当前用户身份」，详见 [`doc/api-reference.md`](../../doc/specified-version-adaptation/api-reference.md) §1.1 |

---

## 四、部署步骤

### 1. 建库

```bash
mysql -h <DB_HOST> -P <DB_PORT> -u <DB_USER> -p < schema.sql
```

> **也可以不跑这一步**：应用启动时会自动执客户置的 `schema.sql`（`CREATE TABLE IF NOT EXISTS`，幂等），
> 存量库缺表时自动补齐。手工执行是为了走 DBA 流程 / 审计。两种方式等价。

### 2. 配置

```bash
cp .env.example .env
vi .env
```

**⚠️ 必配项（漏配后果见括号）**：

| 键 | 漏配后果 |
|---|---|
| `DB_URL` / `DB_USERNAME` / `DB_PASSWORD` | 应用起不来 |
| **`EDD_DB_URL` / `EDD_DB_USER` / `EDD_DB_PASSWORD`** | **溯源面板 / 质检面板 / 评分面板三处静默空白**（不报错、无日志，极难排查）。缺省复用主库，但**必须显式确认** |
| `REDIS_URL` | 会话上下文不落库 |
| `MINIO_ENDPOINT` / `MINIO_ACCESS_KEY` / `MINIO_SECRET_KEY` | Skill 上下传、报告导出不可用 |
| `API_KEY` / `API_BASE` / `MODEL_NAME` | 无法调用模型 |
| **模型「默认」标记**（管理面模型列表里的绿色「默认」徽标 → `model_config.is_default`） | **不致命**（2026-10-25 起兜底不再返空，且已限定 `category='llm'`）⇒ **不设也能跑**。设它是为**明确表达意图**：配了多个 llm 模型时，不设默认就由「第一个 active」决定用哪个。 |
| **⚠️ 管理面「默认模型配置」三个下拉**（对话 / 写作 / 分类与编排） | **只对一部分链路生效**：章节正文写作、协调层/对话、采集、意图识别 ✅；**大纲生成 / 大纲修订 / 改写计划 / 章节修订 / 评分裁判 / 溯源闸 ❌**（这些走代理通道，代理侧不读路由表）⇒ 同一份报告里两个环节可能用**不同模型**。**交付时须告知客户别依赖它控制全部环节**，把「默认模型」配成你希望兜底用的那个。已知缺陷，跟踪 **issue #46**。 |
| `CRYPTO_AES_KEY` | 密钥类配置（apiKey 等）加解密失败 |
| ~~`JWT_SECRET`~~ | ⚠️ **待退役**——**认证已确认改由客户提供**，`jjwt` / `spring-security-crypto` 将整项退役，本组变量随之删除。**当前版本仍需配置**（不配则登录不可用；≥32 字节，勿用示例值） |
| `REGISTRY_SERVICE_TOKEN` | 内部通道失守 |
| **`ALLOW_PROD_WRITE=1`** | 置 0（或漏配为默认 dry-run）时**溯源 / 质检 / 可解释性面板全部静默空白** |
| `MCP_SEARCH_BASE_URL` | 首启不种子化检索源（可后续在管理面手工注册） |
| **`FIN_MCP_SOURCES_URL`** | 编排页「检索引擎」下拉**静默为空**（应用内默认值是两个占位符，全候选失败只留一行 WARN） |
| **`SR_SEED_DIR`** | **内置「自由写作」智能体与其技能不会预置**（见 §4.5）——只打一行 INFO 跳过，界面上看不出原因 |

### 3. 启动

```bash
# 先起检索聚合进程
./start-mcp.sh

# 再起主进程
./start-lead.sh
```

或手工：

```bash
set -a; . ./.env; set +a
java -jar lib/fin-mcp-server-<ver>.jar --server.port=8085 &
java -jar lib/lead-agent-<ver>.jar   --server.port=8080 &
```

### 4. 验证

```bash
# 主进程存活
curl -s http://127.0.0.1:8080/api/platform-caps

# 检索聚合进程存活
curl -s http://127.0.0.1:8085/sources

# 已注册的 MCP 服务（配了 MCP_SEARCH_BASE_URL 时应看到 web-search-petal / web-search-smartnet）
curl -s http://127.0.0.1:8080/registry/mcp-services
```

### 4.5 ⚠️ 内置资产种子（`seed/` + `SR_SEED_DIR`）

平台**自带一个「自由写作」智能体**（`free_report_v1`，行 id `free-report-v1`）及其依赖技能
（`consulting-analysis`）。它们**不在代码里，而是启动时从种子目录预置的**：

```
seed/
  free-report-agent-def.json       → agent_definitions 行（published）
  skills/consulting-analysis.zip   → 上传 MinIO + skill 行 + 热加载（published）
  agent-templates.json             → 智能体模板快照（导入/导出用；可为空数组）
```

启动时 `FreeWritingPresetSeeder` 会：① 技能补缺（走 `doUpload` 同一管线：闸/MinIO/入库/热加载）
→ ② def 补缺 → ③ publish + 注册。**只补缺不覆盖**，重复启动幂等。

**⚠️ 目录缺失或 `SR_SEED_DIR` 没配，不会报任何错**——seeder 只打一行 INFO 就跳过，结果是
「智能体列表里没有自由写作、技能列表里没有 consulting-analysis」，**界面上完全看不出原因**。
（2026-10-24 部署实测踩到，与 `FIN_MCP_SOURCES_URL` 属同一类「静默降级」缺口。）

**配置**：把本包的 `seed/` 放到部署目录，然后 `.env` 里
`SR_SEED_DIR="/opt/smart-research/seed"`（指向它）。
解析顺序：`SR_SEED_DIR` env > `-Dsr.seed.dir` > `/app/seed`（容器镜像内路径）。

**验证**：重启后日志应出现三行
```
自由写作依赖技能已预置: consulting-analysis（... bytes，published）
自由写作 def 已预置: free_report_v1（行 id=free-report-v1）
自由写作已发布并注册: free_report_v1
```
且 `GET /api/user/platform-stats` 的 `agents.count ≥ 1`、`skills.count ≥ 1`。

---

## 五、注意事项

### 5.1 对接客户自建 MCP server —— 现成能力，零改造

管理面 `@ /registry/mcp-services`：`GET` 列表 / `POST` 新增 / `PUT /{name}` 改 / `DELETE /{name}` 删 / `PUT /{name}/enabled` 启停 / **`POST /{name}/test` 连通性自测**。

支持的注册字段：`transport`（**SSE / StreamableHTTP / Stdio / OpenAPI / Playwright**）· `url` · `command` · `args` · `cwd` · `env` · **`headers`（认证头，供客户网关鉴权）** · `timeout_s` · `shared` · `enabled` · `description`。

> **⚠️ 检索类 MCP server 的命名契约（必须遵守）**：
> - 注册名必须以 **`web-search-`** 开头 —— 否则不会被溯源装饰器包装，**溯源静默不落库**；
> - 工具名必须是 **`web_search_*`**（或含 `*_websearch`）—— 否则溯源分类失效，并连带影响写手工具白名单等 7 处判定。
>
> 两条都是**配置约定、零代码**，但违反了「检索能用、溯源静默不落库」，极难排查。

### 5.2 数据库方言

⚠️ 客户使用 **GaussDB**，**具体形态待确认**——形态直接决定改造量（~0.5 / 1～2 / 4～6 人天三档）。
完整问题清单（11 项）见《GaussDB 对接确认清单》；我方已识别的适配点见 [`doc/dependencies.md`](../../doc/specified-version-adaptation/dependencies.md) §5。

**当前状态**：`schema.sql` 与全部连接串模板均按 **MySQL 8** 编写。

### 5.3 前端与认证

- **前端**：本包**不交付前端**。客户自研前端对接时按 [`doc/api-reference.md`](../../doc/specified-version-adaptation/api-reference.md) 对接；`lead-agent` **不托管 `static/`**（`STATIC_DIR` 不配），根路径 404 属设计使然。
- **认证**：**由客户提供**（SSO / 统一鉴权）。我方 `jjwt` / `spring-security-crypto` **整项退役**；⚠️ **但客户必须传入可信的 `userId`**——会话、上传文件、知识库、模型、Token 统计**全部按 `userId` 做归属隔离**，该值可被伪造则用户间会互相看到数据。详见 [`doc/api-reference.md`](../../doc/specified-version-adaptation/api-reference.md) §1.1。

---

## 六、排障速查

| 现象 | 先查 |
|---|---|
| 溯源 / 质检 / 评分面板空白 | `ALLOW_PROD_WRITE=1`？`EDD_DB_*` 三件配了？ |
| 报告「参考信源」清单与正文角标为空 | MCP 注册名是否 `web-search-` 开头？工具名是否 `web_search_*`？ |
| 概览页时间筛选 / Top5 排序乱 | `created_at` 是否为空 ⇒ 建表脚本是否执行成功 |
| 智能体定义保存后不生效 | 日志有无唯一键冲突 |
| 启动即失败 | `.env` 的 `DB_*`；JDK 是否 17 |
