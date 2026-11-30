# 股票组合风险评估 - 测试套件

## 目录结构

```
testcase/
├── README.md                    # 本文件
├── ut/                          # 单元测试（无需网络/数据源）
│   ├── conftest.py
│   ├── requirements-dev.txt
│   ├── test_capm_calculator.py
│   ├── test_risk_decomposer.py
│   ├── test_portfolio_evaluator.py
│   └── test_portfolio_builder.py
└── e2e/                         # 端到端测试
    ├── conftest.py
    ├── requirements-dev.txt
    └── test_full_pipeline.py
```

## 快速开始

### 安装测试依赖

```bash
pip install -r testcase/ut/requirements-dev.txt
pip install -r testcase/e2e/requirements-dev.txt
```

### 运行所有测试

```bash
pytest testcase/ -v
```

### 仅运行单元测试

```bash
pytest testcase/ut/ -v
```

### 仅运行端到端测试

```bash
pytest testcase/e2e/ -v
```

## 测试用例清单

### 单元测试 (UT)

| 文件 | 测试项 | 说明 |
|------|--------|------|
| test_capm_calculator.py | 4 | CAPM回归计算、Alpha/Beta估计、统计显著性 |
| test_risk_decomposer.py | 4 | 风险拆解、系统性/非系统性风险比例 |
| test_portfolio_evaluator.py | 5 | 100分制评分、各维度得分、评级映射 |
| test_portfolio_builder.py | 5 | 组合加权收益、权重计算、权重校验 |

### 端到端测试 (E2E)

| 文件 | 测试项 | 说明 |
|------|--------|------|
| test_full_pipeline.py | 4 | 完整数据流：模拟数据→CAPM→风险拆解→评分→建议 |

## 测试依赖

| 依赖 | 用途 |
|------|------|
| pytest ≥ 8.0 | 测试框架 |
| statsmodels | 回归计算 |
| numpy, pandas, scipy | 科学计算 |
