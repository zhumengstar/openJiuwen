# Entity Risk Logistic Model — 测试说明

## 测试结构

```
testcase/
├── README.md
├── ut/                          # 单元测试
│   ├── conftest.py              # 共享 fixtures
│   ├── requirements-dev.txt
│   ├── test_simulator.py        # 模拟数据生成器
│   ├── test_feature_engineering.py  # 特征工程 (WOE/IV/VIF)
│   ├── test_logistic_model.py   # Logistic 回归模型
│   ├── test_evaluation.py       # 模型评估 (AUC/KS/PSI)
│   └── test_risk_scorer.py      # 风险评分 & 阈值优化
└── e2e/                         # 端到端测试
    ├── conftest.py
    ├── requirements-dev.txt
    └── test_full_pipeline.py    # 完整流水线验证
```

## 运行测试

### 安装测试依赖
```bash
pip install -r testcase/ut/requirements-dev.txt
```

### 运行单元测试
```bash
cd entity-risk-logistic-model
python -m pytest testcase/ut/ -v
```

### 运行端到端测试
```bash
python -m pytest testcase/e2e/ -v
```

### 运行全部测试
```bash
python -m pytest testcase/ -v
```

### 生成覆盖率报告
```bash
python -m pytest testcase/ --cov=agent/risk_engine --cov-report=html
```
