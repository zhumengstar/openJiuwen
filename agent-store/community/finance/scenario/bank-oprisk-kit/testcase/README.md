# bank-oprisk-kit · 测试说明

## 运行测试

```bash
# 在 bank-oprisk-kit 根目录执行
pytest testcase/
```

`pyproject.toml` 已设置 `pythonpath = ["agent"]`，因此 `oprisk_engine` 可直接导入。

## 目录结构

```
testcase/
├── README.md
├── ut/                        # 单元测试
│   ├── conftest.py            # 共享夹具（sim_data / loss_event_row）
│   ├── test_schemas.py        # pydantic 数据契约校验
│   ├── test_data_generator.py # 模拟数据生成（可复现 / 结构正确）
│   ├── test_ldc.py            # 损失数据收集聚合
│   ├── test_rcsa.py           # 风险与控制自评估
│   ├── test_kri.py            # 关键风险指标三态判定
│   ├── test_scenario_analysis.py # 情景分析（蒙特卡洛）
│   ├── test_capital.py        # 基本指标法 + 新标准法（手算断言）
│   └── test_experimental.py   # Logistic / 异常检测
└── e2e/                       # 端到端测试
    ├── conftest.py            # Flask test_client 夹具
    ├── test_full_pipeline.py  # 引擎全流程（产出真实文件）
    └── test_api.py            # Flask API 全链路
```

## 测试覆盖要点

- **pydantic 校验**：字段约束（`loss_amount >= 0`、`inherent_risk ∈ 1..5`、枚举、`gt=0`）。
- **数据生成**：固定种子可复现、列结构与枚举值正确。
- **四大工具**：LDC 聚合正确性、RCSA 残余风险公式、KRI 三态、情景 EL/VaR/UL。
- **监管资本**：BIA 手算断言；TSA 分量分解（`BI = ILDC+SC+FC`、`ORC = BIC×ILM`、ILM 边界 `LC=BIC→1`、`LC=0→ln(e−1)`）。
- **实验扩展**：Logistic 可分数据高准确率、IQR/z-score 检出离群点。
- **e2e**：`simulate → analyze → trace(8 步) → charts → 下载 → wiki` 全链路。

> 端到端测试的「运行分析」使用 `n_simulations=2000` 以加速，生产演示默认 `100000`。
