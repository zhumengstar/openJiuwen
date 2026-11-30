# risk-llm-coach · 银行风控智能交互编排


| 中文名称 | 银行风控智能交互编排     |
| ---- | -------------- |
| 英文名称 | risk-llm-coach |

面向银行风险管理场景的**自然语言交互编排器**：客户用一句话提出风险诉求，
系统自动识别意图并路由到 **6 个银行风控引擎**（同仓 scenario 兄弟工程），
触发**模拟数据生成 → 计量评估 → 结果讲解**，并配套展示计算过程图表与
引擎业务逻辑文档。全部运行依赖**模拟数据集**，仅用于学习、演示与原型验证。

> ## ⚠️ 合规声明（使用前必读）
>
> 1. 本项目为**算法原型演示**，不等于银行生产系统，不能直接用于监管报送；
> 2. 所有下游引擎均使用**模拟数据**，监管系数为教学示意值，以国家金融监督
>    管理总局正式文件为准；规则更新需人工同步；
> 3. VaR/模型存在模型风险；大模型路由与讲解仅作辅助，不替代任何监管口径；
> 4. 不接入真实敏感业务数据。

## 能做什么（示例提问）

| 客户诉求 | 路由引擎 | 主要输出 |
|----------|----------|----------|
| "分析流动性覆盖率 LCR 是否达标" | 流动性风险（LCR/NSFR/缺口/挤兑） | LCR/NSFR/比例、缺口表、压力情景、What-If |
| "算交易组合 10 天 VaR 与压力" | 市场风险（VaR/sVaR/标准法资本） | 三方法 VaR、内部模型法资本、回测三色区 |
| "统计操作风险损失与资本" | 操作风险（LDC/RCSA/KRI/资本） | 损失聚合、情景 VaR、BIA/TSA 资本 |
| "做一笔 FTP 定价与客户盈利" | 内部资金转移定价 | FTP 曲线、客户 EVA/利差、盈亏分布 |
| "对 5000 笔债项算违约概率与评分" | 债项违约 Logistic | AUC/KS、评分卡、违约名单 |
| "评估 3000 家企业主体信用评级" | 企业主体违约 Logistic | 主体评分、评级分布、风险报告 |

## 架构

```
前端聊天页 (dryrun/frontend/index.html)
   │  POST /api/chat {message}
   ▼
FastAPI 后端 (dryrun/backend/app.py, :5306)
   │  coach/coordinator.handle_message
   │   ├─ ① 路由：registry.engines.yaml 关键词加权评分（离线可用）
   │   │     └─ 可选：大模型精化（MAAS 配置时抽取规模/纠正引擎）
   │   ├─ ② 执行：multiprocessing(spawn) 隔离子进程（全新解释器、不经 shell）
   │   │     └─ engine+params 经 job.json → coach.executor.run_job_file
   │   │     └─ 单引擎单进程隔离（debt/entity 引擎包同名 risk_engine，
   │   │        进程隔离规避模块冲突与依赖差异）
   │   └─ ③ 讲解：大模型自然语言总结（未配置回退本地模板）
   ▼
6 个风控引擎 → output/artifacts/{run}/result.json + PNG 图表
```

## 快速开始

```bash
pip install -r requirements.txt

# Web 交互演示
cd dryrun
pip install -r requirements.txt
./start.ps1          # Windows；或 python backend/app.py
# 浏览器打开 http://127.0.0.1:5306/
```

可选：把 `dryrun/.env.example` 复制为 `.env` 并填 MAAS 配置启用大模型路由
精化与结果讲解；未配置时自动回退本地规则与模板，任何环境可运行。

```bash
# 引擎全链路冒烟（六引擎逐一）
cd agent && python -m coach.executor --engine liqrisk --artifacts ../output/smoke
```

## 目录结构

```
risk-llm-coach/
├── agent/
│   └── coach/                    # 编排核心
│       ├── engines.yaml          # 引擎注册表（关键词/默认参数/路径，外置配置）
│       ├── registry.py           # 注册表加载 + 关键词规则路由
│       ├── executor.py           # 引擎执行器（子进程，统一 JSON 结果）
│       ├── runner.py             # 子进程管理（run_engine）
│       ├── coordinator.py        # 对话编排（handle_message）
│       ├── llm.py                # 大模型路由精化 / 结果讲解（含回退）
│       └── docreader.py          # 引擎业务逻辑文档读取
├── dryrun/                       # FastAPI 后端 + 聊天前端 + 启动脚本
├── testcase/ut/                  # 单元 / 集成测试
├── doc/                          # 业务介绍 / 算法规格 / 样例结果
├── notebooks/                    # 预留示例
└── LICENSE / requirements.txt / pyproject.toml / tox.ini
```

## 路由方式（规则 + 大模型）

- **关键词规则（离线可用）**：逐引擎对 `engines.yaml` 关键词做加权命中累计，
  取最高分引擎（同分按注册顺序），客户消息中的数量词会映射到该引擎默认规模
  字段（如 `n_samples`）；
- **大模型精化（可选）**：将规则预选与客户诉求交给 OpenAI 兼容接口，返回
  `{engine_id, params_override}` 覆盖规则结果；调用失败自动沿用规则结果。

## 结果展示（统一 schema）

executor 为每个引擎输出统一结构，前端据此渲染：

- `summary_rows`：指标卡片（LCR、VaR、AUC、资本……）
- `sections`：结构化章节（分子分母明细、区域抵消、评分分布……）
- `narrative`：计算过程摘要（Markdown）
- `charts`：图表等产物（经 `/api/artifact` 受控访问，允许 `.png`/`.csv`/`.md`/`.json`）
- 配套 `/api/engine/{id}/doc`：引擎业务介绍 / 算法规格（公式 ↔ 代码）文档

## 文档

- [业务介绍](doc/business_intro.md)
- [算法规格](doc/algorithm_spec.md)
- [样例结果](doc/sample_result.md)
- [Web 演示](dryrun/README.md)

## 测试

```bash
pytest testcase/ -v
```

## License

Apache License 2.0，详见 [LICENSE](LICENSE)。

## 基本功能

- 见下文各节与源码目录说明

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 金融场景研发 / 联调人员 |
| 典型触发 | 按本目录 README 启动或导入资产 |
| 金融子域 | 见本资产标题 |
| 输入 | 见快速开始 / 主要入口 |
| 输出 | 见快速开始 / 主要入口 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 见目录 | Agent 实现 |
| `dryrun/` | 见目录 | 可运行样板 |
| `skills/` | 见目录 | 多为 `*.ref.yaml` → workshop |
| `mcp/` | 见目录 | 多为 `*.ref.yaml` → workshop |
| `tools/` | 见目录 | 多为 `*.ref.yaml` → workshop |
| `dataset/` | 见目录 | 脱敏样例 |
| `model/` | 见目录 | 模型相关 |
| `doc/` | 见目录 | 额外文档 |
| `testcase/` | 见目录 | 测试用例 |

## workshop 引用

- skill / mcp / tool：见本目录 `*.ref.yaml` 或子目录说明；无则填「无」

## 如何运行

优先查看 `dryrun/` 下 README；无 dryrun 时查看 `agent/` 下 README。
