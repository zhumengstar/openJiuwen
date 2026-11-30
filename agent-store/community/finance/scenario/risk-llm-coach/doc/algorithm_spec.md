# risk-llm-coach — 算法规格（编排口径 ↔ 代码映射）

> 说明：本工程不含金融监管折算系数，监管系数在**被调用的下游引擎**各自的
> config.yaml 中；这里记录「路由—执行—讲解」的编排算法与统一数据契约。

## 1. 引擎注册表（`coach/engines.yaml` ↔ `registry.load_registry`）

每引擎字段：

| 字段 | 含义 |
|------|------|
| id / label | 引擎标识与展示名 |
| agent_dir | 下游引擎 agent 目录（追加进子进程 sys.path） |
| keywords | 路由关键词权重表（3=强/2=中/1=弱） |
| defaults | 该引擎模拟默认参数（数量词可覆盖的首个规模字段：n_samples/n_events/n_assets…） |

## 2. 关键词规则路由（`registry.route_by_rules`）

```
score(e) = Σ keywords[k]  对所有 消息文本大写 中包含的关键词 k
路由结果 = argmax score(e)；得分相同按注册顺序（liqrisk→…→entity）
score 全为 0 → 抛出「未能识别主题」，前端返回帮助文案
```

数量词抽取：正则 `(\d[\d,]*)` 命中后将数值写入该引擎 defaults 中第一个
「样本/事件/资产」类规模字段（映射表 `_SAMPLE_FIELDS`），失败用默认值。

## 3. 大模型路由精化（`coach/llm.refine_route`，可选）

- 条件：`MAAS_*`/`LLM_*` 配置有效（`LLMConfig.configured`）；
- 输入：规则预选 + 客户消息 + 各引擎 defaults 参数说明；
- 输出 JSON：`{"engine_id", "reason", "params_override": {...}}`；
- 校验：engine_id 必须存在；params_override 键必须在该引擎 defaults 内且为
  数值；解析/校验失败一律返回 None，沿用规则结果（`routed_by=llm_fallback`）。

## 4. 执行层（`coach.executor` + `coach.runner`）

- runner 把引擎 id 与参数写入运行目录 `job.json`，用 `multiprocessing`(spawn)
  启动**全新解释器的隔离子进程**，调用 `coach.executor.run_job_file(job, run)`；
  数据不进命令行、不经 shell（无 shell/命令注入面）；
- executor 内把引擎 agent_dir `sys.path.append` 后按引擎执行对应教学流水线，
  生成图表到 artifacts 目录并写出 `result.json`；
- debt/entity 引擎包同名 risk_engine，**每个隔离子进程只加载一个 agent_dir**，
  从根上规避同名包与依赖差异；结果错误被捕获写入 `result.error`。

### 统一结果 schema

```
result.json:
  engine_id / engine_label / param_version / engine_version / params_used
  disclaimer
  summary_rows:  [{name, value}, ...]                       # 指标卡
  sections:      [{title, rows:[[k,v]], tables:[{caption,columns,rows}]}]
  narrative:     markdown 计算过程
  charts:        [{name, file(相对 artifacts 根)}]
```

## 5. 讲解层（`coach.llm.chat_explain`）

- 大模型可用：以结果摘要构造提示 → 输出 ≤250 字通俗讲解（含总体判断、
  2~3 个关键指标解读、一条提示），不编造数字；
- 未配置/失败：本地模板拼接 `「已为您完成 …」+ 关键指标列表 + 免责声明`。

## 6. 文档展示（`coach.docreader`）

- `intro` → 下游 doc/business_intro.md（业务逻辑）
- `algorithm` → 下游 doc/algorithm_spec.md（公式 ↔ 代码）
- 经 `GET /api/engine/{id}/doc?kind=` 提供，供前端「业务逻辑说明」页签。

## 7. 产物访问控制（backend `/api/artifact`）

仅允许 `artifacts` 根目录下相对路径且以 `.png` / `.csv` / `.md` / `.json`
结尾的文件（做 normpath 与绝对路径前缀校验，防目录穿越）；PNG 默认内联展示，
其余类型可按需下载。引擎每次运行写入独立 run 目录，文件互不覆盖。

## 8. 单元测试对照（`testcase/ut/test_routing.py`）

- 六引擎注册齐全、各关键词命中正确引擎；
- 债项违约 vs 企业主体评级区分；未识别抛错；
- 数量词 → n_samples 映射；
- 无大模型时 handle_message 走规则 + 模板讲解（断言 summary_rows≥5 且结果真实产出）。
