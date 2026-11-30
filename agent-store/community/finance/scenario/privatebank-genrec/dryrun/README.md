# 私银生成式推荐可运行样板

| 中文名称 | 私银生成式推荐可运行样板 |
| ---- | ---------------------- |
| 英文名称 | privatebank-genrec-dryrun |

端到端演示私人银行产品的生成式推荐：客户切换 → 画像 / 行为洞察 → 诉求驱动推荐 → SID 语义编码可视化 → 资产配置报告。

> ⚠️ 客户、产品、持仓、行为日志均为代码合成的模拟数据，仅用于教学 / 演示，不可用于生产。

## 基本功能

- **客户工作台**：客户列表切换、画像卡片、持仓 / 行为洞察、需求输入与推荐列表
- **生成式推荐**：诉求 + 画像向量融合 → RQ-Kmeans 语义 SID 逐层解码生成候选 → LLM 生成推荐理由
- **OneRec 原理演示**：产品向量、三层语义 ID、PCA 降维散点、token 序列可视化；生成式推荐 vs LLM 文本推荐对比
- **SID 语义编码**：Qwen3-Embedding-8B 编码 → RQ-Kmeans 分层量化 → `a_xxxx-b_xxxx-c_xxxx`，展示时映射到 OneRec-V1 标准 8192 码本
- **产品目录管理**：产品清单、按 SID 查详情、新增产品（增量分配语义 SID）、删除产品
- **资产配置报告**：战略配置 / 产品推荐 / 风险评估
- **对话式推荐**：SSE 流式返回推荐过程与结果
- **效果看板**：QPS、P50 / P95 延迟、缓存命中率、降级次数
- **缓存与降级**：Redis 结果缓存；MaaS 超时 / 异常时回退规则引擎，`MAAS_MODE=mock` 可无 Key 运行

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 销售 Demo / 内部联调 / 验收 |
| 对应场景 | [`../`](../) `privatebank-genrec` |
| 依赖 Agent | 本目录内嵌（`backend/app/services/` 内含推荐编排与 MaaS 网关） |

## 架构概览

```
Vue 3 前端 (frontend-vue, :8080)
        │  /api/*（Nginx 反向代理）
        ▼
FastAPI 后端 (backend/app, :8000)  ──▶  MySQL 8.0（8 张业务表）
        │                            └▶  Redis 6（画像 / 结果缓存）
        ▼
MaaS 网关（Qwen3-32b 对话 / Qwen3-Embedding-8B 编码）
        │
        ▼
embedding_service（RQ-Kmeans 语义 SID，写回 product_sid）
```

四个容器由 `docker-compose.yml` 编排：`mysql`、`redis`、`backend`、`frontend`。

## 快速开始

环境要求：Docker Desktop（含 Docker Compose）。

```bash
# 1. 配置
cd dryrun
cp .env.example .env          # Windows: copy .env.example .env
# 编辑 .env，填入 DASHSCOPE_API_KEY / MAAS_API_BASE / EMBEDDING_API_KEY / EMBEDDING_API_BASE

# 2. 启动（含依赖安装与前端构建；backend 启动时自动初始化数据）
docker compose up -d --build

# 3. 验收
# 前端工作台    http://localhost:8080
# 后端 API 文档  http://localhost:8000/docs
# MySQL         localhost:3307
# Redis         localhost:6379
```

backend 启动时会自动完成数据初始化（都只在**对应表为空**时执行，失败只记 warning、不阻断启动）：

1. **模拟数据**：客户 20 条（前 5 条为固定演示画像）、产品 60 只（八大类）、持仓 / 行为日志 / 风险测评若干
2. **产品语义 SID**：按「产品向量 → RQ-Kmeans 三层量化」为每只产品生成 `a_xxxx-b_xxxx-c_xxxx` 写入 `product_sid`
   （需配置 `EMBEDDING_API_KEY`；未配置时跳过并记 warning，服务照常启动）

因此全新环境一条 `docker compose up -d --build` 即可得到可用状态，**无需手动灌数据**；重启不会重复导入。

需要重灌数据或重建 SID 时：

```bash
# 重灌模拟数据（会 upsert 客户/产品，并清空重建 holding / behavior_log / risk_profile）
docker compose exec backend python scripts/seed_data.py --force
```

- 重建 SID：在「OneRec 原理」页点「重新生成 SID」按钮
- 两个开关可分别关闭：`SEED_INIT_MODE=off`（不自动灌数据）、`SID_INIT_MODE=off`（不自动生成 SID）

> 模拟数据含随机成分，`--force` 重跑会换一批随机画像与产品参数，建议随后重建一次 SID。

验收路径：

1. 打开工作台，切换客户 → 画像、持仓、推荐列表随之变化
2. 输入诉求（如「推荐一些低风险的固收产品」）→ 推荐结果更新
3. 「OneRec 原理」页查看向量 / 语义 ID / token 序列，并对比 LLM 文本推荐
4. 「产品目录」页新增产品 → 自动分配语义 SID；按 SID 查询详情
5. 「监控」页查看 QPS / 延迟 / 缓存命中率
6. 客户报告页生成资产配置建议

### 无需真实 Key 的 Mock 模式

`.env` 中设置 `MAAS_MODE=mock`，推荐与报告走内置规则引擎，可在无大模型 Key 时跑通全流程
（语义 SID 与向量检索仍需 Embedding Key，未配置时自动跳过）。

## 目录说明

| 路径 | 说明 |
|------|------|
| `backend/app/` | FastAPI 应用：`api/` 路由、`services/` 业务、`db/` ORM、`cache/` Redis、`models/` Pydantic |
| `backend/scripts/` | 模拟数据生成与入库（`seed_data.py` 为统一入口）、`init_db.sql` 建表 |
| `backend/tests/` | 后端接口测试（pytest） |
| `frontend-vue/` | Vue 3 + Vite 前端（Element Plus / Pinia / vue-router / vue-echarts）；`nginx.conf` 为容器内反向代理配置（静态资源 + `/api` 转发 + SSE 关闭缓冲） |
| `sid-encoder/scripts/` | SID 规则码本离线编码（段1 品类 / 段2 风控 / 段3 指纹） |
| `docker-compose.yml` | 四容器编排（固定 compose 项目名 `privatebank-genrec-dryrun`，命名卷以该前缀命名，避免与其它同名目录撞车） |
| `.env.example` | 环境变量样例（复制为 `.env` 使用） |

### 前端页面

| 路由 | 页面 | 说明 |
|------|------|------|
| `/` | Workbench | 客户列表 + 画像 / 洞察 + 需求输入 + 推荐列表 |
| `/report/:customerId` | ReportView | 资产配置报告 |
| `/monitor` | MonitorView | 效果看板（QPS / 延迟 / 缓存 / 降级） |
| `/products` | ProductCatalog | 产品目录与 SID 管理 |
| `/onerec` | OneRecDemo | SID 生成原理 + 生成式推荐 vs LLM 文本推荐 |

## API 接口

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/health` | 健康检查 |
| GET | `/api/users` | 客户列表 |
| POST | `/api/users` | 新增客户（自动生成 `CUST-xxxxx`） |
| DELETE | `/api/users/{customer_id}` | 删除客户（级联清理持仓 / 行为 / 测评 / 留痕与缓存） |
| GET | `/api/user/current` | 客户画像 + 持仓 + 近期行为（`?customer_id=`） |
| POST | `/api/recommend` | 生成式推荐 |
| GET | `/api/chat` | 对话式推荐（SSE 流式，`?customer_id=&message=`） |
| GET | `/api/session/context` | 会话上下文（历史 SID 序列 + 候选 SID） |
| GET | `/api/metrics` | 效果指标（QPS / 延迟 / 缓存命中 / 降级率） |
| POST | `/api/report/asset-allocation` | 资产配置报告 |
| GET | `/api/products` | 产品清单（含语义 SID） |
| POST | `/api/products` | 新增产品（入库 + 增量分配语义 SID） |
| DELETE | `/api/products/{product_id}` | 删除产品（级联删除 SID 与引用记录） |
| GET | `/api/products/sid/{sid}` | 按 SID 查询产品详情（RAG 查询入口） |
| GET | `/api/onerec/demo` | SID 生成演示数据（向量 + 三层语义 ID + PCA） |
| POST | `/api/onerec/recommend` | 生成式推荐演示（诉求 + 画像 → 候选 SID + 理由） |
| POST | `/api/onerec/vs_llm` | 生成式推荐 vs LLM 文本推荐对比 |
| POST | `/api/onerec/rebuild_sids` | 清空 product_sid 并重新生成全部语义 SID |

## SID 语义编码

产品先经 **Qwen3-Embedding-8B** 编码为语义向量，再用 **RQ-Kmeans** 分层残差量化：

编码文本由产品字段拼接而成：名称 · 细分类 · 资产类别 · 生命周期标签 · 产品特点 · 发行机构 ·
**期限 · 预期收益 · 风险等级**（后三项同样参与语义向量化，用于拉大产品间向量区分度）。

| 层 | 名称 | 含义 |
|----|------|------|
| L1 | 语义码 `a_xxxx` | RQ-Kmeans 学习得到，共享前缀代表语义相近 |
| L2 | 语义码 `b_xxxx` | 在 L1 子组内残差递进量化 |
| L3 | 消歧码 `c_xxxx` | 组内唯一编号，保证完整 `(a,b,c)` 组合唯一 |

- 完整 SID 形如 `a_0512-b_3328-c_1025`；token 序列为
  `<|item_begin|><item_a_0512><item_b_3328><item_c_1025><|item_end|>`
- 展示时把码值映射到 OneRec-V1 标准 8192 码本空间（0-8191），与论文视觉一致
- 量化结果确定（按产品 ID 固定顺序拟合），并写回 `product_sid` 表持久化，
  保证产品库、原理页、工作台使用同一套 SID
- 新增产品采用**增量分配**（不重新拟合），已有产品 SID 保持不变

> `sid-encoder/scripts/` 另提供基于人工码本的规则编码（段1 品类 / 段2 风控 / 段3 指纹，形如 `111-0C1-3A8`），
> 用于离线批量生成与码本规则演示。

## 配置与安全

| 变量 | 说明 |
|------|------|
| `DASHSCOPE_API_KEY` | MaaS 对话模型 Key |
| `MAAS_API_BASE` / `MAAS_MODEL` | MaaS 网关地址与模型（默认 `qwen3-32b`） |
| `MAAS_MODE` | `real` \| `mock`（mock 走规则引擎，无需 Key） |
| `MAAS_THINKING` | 思考模式：空 / `disabled` / `enabled` 等 |
| `MAAS_DEADLINE_SECONDS` / `MAAS_READ_TIMEOUT` | 全局 deadline 与单次读超时 |
| `EMBEDDING_MODEL` / `EMBEDDING_API_BASE` / `EMBEDDING_API_KEY` | 语义编码独立配置 |
| `SID_INIT_MODE` | product_sid 启动初始化：`auto`（默认，空表才生成）\| `off` |
| `SEED_INIT_MODE` | 模拟数据启动初始化：`auto`（默认，库为空才导入）\| `off` |
| `MYSQL_*` / `REDIS_*` | 数据库与缓存连接 |
| `CACHE_ENABLED` | 推荐结果缓存开关（调试可关闭绕过缓存） |

- 敏感配置仅放 `.env`（参考 `.env.example`），禁止提交密钥；示例文件中的口令 / Key 一律使用占位符
- 演示语料须脱敏，全部业务数据为代码合成模拟数据，不涉及真实客户 PII 与真实金融机构数据

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| Agent | 本目录内嵌（`backend/app/services/`） |
| workshop Skill/MCP/Tool | 无 |
| 后端应用 | [`backend/app/main.py`](backend/app/main.py) |
| 推荐编排 | [`backend/app/services/recommender.py`](backend/app/services/recommender.py) |
| 语义编码 | [`backend/app/services/embedding_service.py`](backend/app/services/embedding_service.py) |
| OneRec 原理 | [`backend/app/services/onerec_demo.py`](backend/app/services/onerec_demo.py) |
| 数据初始化 | [`backend/scripts/seed_data.py`](backend/scripts/seed_data.py) |
