# bank-liqrisk-kit · 测试说明

## 运行测试

```bash
# 在 bank-liqrisk-kit 根目录执行
pytest testcase/
```

`pyproject.toml` 已设置 `pythonpath = ["agent"]`，因此 `liqrisk_engine` 可直接导入。
也可用 `tox` 一键运行（见根目录 `tox.ini`）。

## 目录结构

```
testcase/
├── README.md
├── ut/                          # 单元测试
│   ├── conftest.py             # 共享夹具（params / sim_data 小规模模拟集）
│   ├── requirements-dev.txt
│   ├── test_schemas.py         # pydantic 数据契约校验
│   ├── test_params.py          # config.yaml 加载 / 时间桶映射
│   ├── test_data_generator.py  # 模拟数据（可复现 / 资产负债平衡 / 校验 / CSV）
│   ├── test_cashflow.py        # 现金流分桶与行为模型（手工断言）
│   ├── test_lcr.py             # LCR：HQLA 上限瀑布 / 流出流入 / 75% 封顶
│   ├── test_nsfr.py            # NSFR：ASF / RSF 加权（手工断言）
│   ├── test_ratios.py          # 流动性比例 / 匹配率 / 充足率 / 告警
│   ├── test_stress.py          # 压力测试：公式复算 / 单调性 / 生存周期
│   ├── test_whatif.py          # What-If：动作落账规则 + 指标前后对比
│   ├── test_storage.py         # SQLite 指标时序存取
│   └── test_llm_analysis.py    # 提示词 / 配置判定 / 规则回退
└── e2e/                         # 端到端测试
    ├── conftest.py             # sys.path 注入 + FastAPI TestClient 夹具
    ├── requirements-dev.txt
    ├── test_full_pipeline.py   # 引擎 Step 1~8 全流程（产出真实文件）
    └── test_api.py             # FastAPI API 全链路
```

## 测试覆盖要点

- **pydantic 契约**：金额 `gt=0`、`remaining_days ≥ −1`、币种/枚举合法性校验。
- **参数外置**：`config.yaml` 版本缺失报错、自定义配置覆盖生效、时间桶边界映射。
- **数据生成**：固定种子可复现、资产负债平衡（折 CNY）、权益约 8%、`validate_data` 通过。
- **现金流分桶**：活期存款沉淀率（零售 70%/对公 55%）、无到期贷款周转、表外支取率、
  分币种折 CNY 与本外币拆分的手工断言。
- **LCR**：一级/2A/2B 扣减，二级 40% 与 2B 15% 上限瀑布（超出先扣 2B），已质押剔除，
  流入封顶 75% 触发/未触发，NCOF≤0 → inf，分币种口径比例不变。
- **NSFR**：ASF 七类 / RSF 十三类系数手工断言，表外 5%，RSF=0 → inf。
- **辅助指标**：流动性比例 ≤1 年口径、匹配率三档加权、充足率与 LCR 分母一致性、告警过滤。
- **压力测试**：9 情景（3 档 × 3 类）逐情景公式复算、压力后 LCR ≤ 基期、
  最不利情景取最小值、生存周期逐桶累计（含 30 天内流入减少）。
- **What-If**：存款流失/购债（现金不足转同业负债）/同业到期/质押的落账规则，
  质押 HQLA 必降 LCR，原台账不被修改。
- **存储与报表**：5 指标落库/累计/按指标过滤；Markdown/Excel/CSV/JSON/4 图表产出齐备。
- **e2e API**：`simulate → analyze → metrics/cashflows/lcr/nsfr/stress →
  whatif → charts → report/llm-analysis → 下载` 全链路及 400 前置条件校验。

> e2e 测试清除 `MAAS_*`/`LLM_*` 环境变量，智能分析固定走内置规则回退；
> 模拟规模取 60/48/18 笔以加速，生产演示默认 150/120/30 笔。
