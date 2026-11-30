# Bank FTP Transfer Pricing — 测试说明

## 测试结构

```
testcase/
├── README.md
├── ut/                          # 单元测试
│   ├── conftest.py              # 共享 fixtures
│   ├── requirements-dev.txt
│   ├── test_curve_builder.py    # 收益率曲线构建 & 插值
│   ├── test_data_generator.py   # 模拟数据生成器
│   ├── test_ftp_calc.py         # FTP 定价引擎（期限匹配 / 现金流）
│   ├── test_customer_profit.py  # 客户盈利聚合 & EVA
│   ├── test_scenario.py         # 升息 / 降息场景模拟
│   └── test_report_export.py    # Excel / Markdown 报表 & 图表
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
cd bank-ftp-transfer-pricing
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
python -m pytest testcase/ --cov=agent/ftp_engine --cov-report=html
```

## 测试说明

- 测试数据均为小规模合成数据（`FtpSimulationConfig(n_deposits=80, n_loans=70)`），秒级完成。
- 定价结果对已知样例输入做**回归校验**：如 1Y 存款的 `curve_rate` 应等于 1Y 曲线点 2.5%，保证代码修改不破坏核心逻辑。
- 随机种子固定（`seed=42` / `seed=99`），测试可复现。
