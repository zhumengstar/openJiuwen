# product_sid 启动自动生成与一键重建 — 设计

## 1. 背景

`product_sid` 表是语义 SID 的持久化载体。当前它的初始化完全依赖人工步骤：

1. `docker compose up` → MySQL 首次初始化执行 `init_db.sql`，`product_sid` 建为**空表**
2. `seed_data.py` 灌入 60 个产品，**不写** `product_sid`
3. 必须**手动**执行 `sid-encoder/scripts/generate_sids.py` 播种规则 SID
4. 首次访问推荐 / 原理页时，`embedding_service.ensure_initialized` 才把规则 SID **覆盖**为语义 SID

由此产生三个问题：

- **隐式依赖**：漏掉第 3 步，`product_sid` 保持空表，语义链路空转（原理页报「embedding 未就绪」、推荐候选为空）
- **无法自愈**：`ensure_initialized` 只 `UPDATE` 已有行、不 `INSERT`，空表永远补不回来
- **假就绪**：空表时它仍把 `_ready` 置 `True`（0 个向量），同进程内不再重试

## 2. 关键事实

`_product_text(p, sid_str='')` 的 `sid_str` 参数**收下但从未使用**，产品语义文本只由
`name / category / asset_class / life_stage_tags / features / issuer_name` 拼成。

因此**规则 SID 不是语义编码的输入**：`generate_sids.py` 之所以必需，唯一原因是
`ensure_initialized` 里的 `if not sid: continue` 过滤。去掉该过滤并补上 `INSERT`，
即可由 backend 一步直接产出语义 SID，且结果与现有「先规则播种、再语义覆盖」的**终值完全相同**
（同样按 `product_id` 排序拟合、同样文本输入、确定性算法）。

## 3. 目标与非目标

**目标**

- 容器启动时若 `product_sid` 为空则自动生成语义 SID，无需任何手动步骤
- 前端 `/onerec` 演示页提供「重新生成 SID」按钮，支持清空后重建
- 生成失败（无 Key / API 不可用）不阻断服务启动，且不破坏库中现有数据

**非目标**

- 不重置其他业务表（`customer / product / holding / behavior_log / risk_profile` 不动）
- 不改动规则码本 `sid-encoder/`（其去留另行决定）
- 不改动 SID 算法本身（仍是 RQ-Kmeans 三层量化）

## 4. 方案

### 4.1 生成逻辑（`backend/app/services/embedding_service.py`）

把 `ensure_initialized` 的主体抽为内部方法 `_build(db, rebuild: bool)`，供启动钩子、
首次请求、按钮接口三条路径复用：

- 加载产品时**不再要求已有 `product_sid` 行**（删除 `if not sid: continue`），仍 `order_by(Product.product_id)` 保证量化确定
- 内存字典的临时键由「旧 sid」改为 `product_id`
- 写库改为 **upsert**：有行 `UPDATE`、无行 `INSERT`（`rebuild=True` 时先 `DELETE FROM product_sid`）
- **先算后写**：量化完成且 `len(vectors) == len(products) > 0` 才动 DB，中途失败不留空表
- `_ready` 仅在上述条件成立时置 `True`

对外方法：

| 方法 | 行为 |
|---|---|
| `ensure_initialized(db)` | `_ready` 短路；未就绪则 `_build(db, rebuild=False)` |
| `rebuild_sids(db)` | 无视 `_ready`，直接 `_build(db, rebuild=True)` |

### 4.2 接口（`backend/app/api/onerec.py`）

```
POST /api/onerec/rebuild_sids
→ 200 {"ok": true,  "count": 60, "duration_ms": 4210, "sample": ["a_0512-b_3328-c_1025", ...]}
→ 200 {"ok": false, "error": "embedding 不可用：未配置 API Key"}
```

统一 200 + `ok` 标志，前端只需一条分支；`sample` 取前 3 条便于演示时肉眼确认。

### 4.3 启动钩子（`backend/app/main.py` lifespan）

`Base.metadata.create_all` 之后：

```python
if settings.sid_init_mode == 'auto':
    # 查 product_sid 行数，为 0 才生成
    await asyncio.wait_for(embedding_service.ensure_initialized(db), timeout=60)
```

- 用 `asyncio.wait_for` 兜住「embedding API 挂住」——当前 `AsyncOpenAI` 客户端未设 timeout，默认 600s，不加护栏会导致容器迟迟不 ready
- 任何异常仅 `logger.warning`，**不阻断启动**（`product_sid` 保持原状，首次请求时仍可惰性重试）

**触发条件是「空表」而非「行数少于产品数」**：启动路径只处理"从未生成过"的情形，逻辑简单且不会在每次重启时写库。若出现部分缺失（例如删过产品、手工改过表），启动不会自动补齐——这类情况由前端按钮的强制重建覆盖。

### 4.4 前端（`/onerec`）

- `frontend-vue/src/api/client.js` 增 `postRebuildSids()`
- `frontend-vue/src/views/OneRecDemo.vue` 在「物品 → 语义离散 ID」节标题区加按钮「重新生成 SID」：
  二次确认（提示将清空并重建全部产品 SID）→ loading → 成功后 `fetchOneRecDemo()` 刷新并提示产品数与耗时 → 失败提示原因

### 4.5 配置与文档

- `backend/app/config.py` 增 `sid_init_mode: str = 'auto'`
- `.env.example` 增 `SID_INIT_MODE=auto`（取值 `auto` / `off`）
- `dryrun/README.md` 快速开始**删除手动 `generate_sids.py` 步骤**，改为「启动自动生成；如需重建，在 `/onerec` 页点按钮」

## 5. 错误处理与并发

| 场景 | 行为 |
|---|---|
| 未配置 API Key | 启动记 warning 并跳过；接口返回 `ok:false` + 原因 |
| embedding API 超时 / 报错 | 启动被 `wait_for(60s)` 截断，记 warning；接口返回 `ok:false` |
| 产品数为 0 | 直接跳过，不视为失败 |
| 启动任务 / 首次请求 / 按钮并发 | `asyncio.Lock` 串行化，避免重复拟合与写库竞争 |

## 6. 数据一致性

- 量化按 `product_id` 固定顺序、算法确定 → 重建产出与原值**相同**的 SID，重建是幂等的
- 重建后内存缓存（`_vectors / _products / _labels / _levels / _rq`）随 `_build` 一并刷新，与 DB 保持同源
- 新增产品仍走 `add_product` 的**增量分配**（不重新拟合），已有产品 SID 不漂移

## 7. 验证

- `python -m compileall` 通过；`fcc scan`（规则 1.0.14）0 问题
- 手动三例：
  1. `DELETE FROM product_sid` → 重启 backend → 表被自动填充，且 `/api/onerec/demo` 返回 60 个产品
  2. `/onerec` 页点「重新生成 SID」→ 提示成功，SID 值与重建前一致（幂等）
  3. 断开 embedding Key → 启动不被阻塞（服务照常起）、接口返回 `ok:false` 原因、库中数据不变

## 8. 影响文件

| 文件 | 改动 |
|---|---|
| `backend/app/services/embedding_service.py` | 抽 `_build`、去 sid 过滤、改 upsert、加 `rebuild_sids`、修 `_ready`、加锁 |
| `backend/app/api/onerec.py` | 新增 `POST /api/onerec/rebuild_sids` |
| `backend/app/main.py` | lifespan 增启动检查与生成 |
| `backend/app/config.py` | 增 `sid_init_mode` |
| `.env.example` | 增 `SID_INIT_MODE` |
| `frontend-vue/src/api/client.js` | 增 `postRebuildSids` |
| `frontend-vue/src/views/OneRecDemo.vue` | 增按钮与交互 |
| `dryrun/README.md` | 更新快速开始与 SID 说明 |
