# 涉案模式挖掘 · Fraud Pattern Mining

[![License](https://img.shields.io/badge/License-MIT-blue)](#)
[![Python](https://img.shields.io/badge/Python-3.10+-green)](#)
[![GitCode](https://img.shields.io/badge/GitCode-openJiuwen-blue)](#)

> **银行风控个人反欺诈涉案模式自动挖掘工具**  
> *Banking Anti-Fraud Pattern Mining Tool*

基于黑样本交易数据的 `feature_trade` 预计算特征，通过 HDBSCAN 密度聚类自动发现涉案模式，生成可视化看板和风控规则建议。

---

## 📋 项目简介 / Description

本项目提供一套完整的**个人反欺诈涉案模式挖掘**解决方案，面向银行风控经理使用。

**核心能力 / Core Capabilities：**

| 中文 | English |
|------|---------|
| 解析 60 维 feature_trade 特征向量 | Parse 60-dim feature_trade vectors |
| 按账户聚合为特征矩阵 | Aggregate per-account feature matrix |
| HDBSCAN 密度聚类 | HDBSCAN density-based clustering |
| 自动识别涉案模式并命名 | Auto-detect and name fraud patterns |
| 生成可视化看板 | Generate visual dashboards |
| 输出风控规则建议 | Output risk control rule suggestions |

---

## 🚀 快速开始 / Quick Start

### 环境要求 / Requirements

- Python 3.10+
- pip

### 安装 / Installation

```bash
# 克隆仓库
git clone https://gitcode.com/openJiuwen/agent-store-skill-fraud-pattern-mining.git
cd agent-store-skill-fraud-pattern-mining

# 安装依赖
pip install -r requirements.txt
```

### 数据准备 / Data Preparation

需要包含 `feature_trade` 列的 CSV 或 Excel 文件。

**核心字段 / Required Fields：**

| 字段 / Field | 说明 / Description |
|-------------|-------------------|
| `customerid` | 客户/账户标识 Account ID |
| `timestamp` | 交易时间 Transaction time |
| `amount` | 交易金额 Amount |
| `balance` | 交易后余额 Balance after txn |
| `record_type` | 1=交易 txn, 2=行为事件 behavior |
| `behavior` | 行为编码 Behavior code |
| `feature_trade` | 60维稀疏特征向量（格式: `idx:val idx:val`） |

### 运行方式 / Usage

#### 方式一：标准入口（推荐）

```python
from src.run import run

result = run(
    input_path="data.csv",
    output_dir="./output",
    min_cluster_size=5,
)
print(f"发现 {result['n_clusters']} 个涉案模式")
```

#### 方式二：命令行

```bash
python scripts/pipeline.py --input data.csv --output ./output --min_cluster_size 5
```

#### 方式三：一键运行

```bash
python scripts/pipeline.py \
  --input data.csv \
  --output ./output \
  --min_cluster_size 5 \
  --grid_search \
  --data_range "2026-01-01 ~ 2026-02-06"
```

### 输出 / Output

```
output/
├── features.csv                  # 特征矩阵 Feature matrix
├── cluster_result.csv            # 聚类结果 Cluster labels
├── cluster_signatures.json       # 特征签名 Feature signatures
├── fraud_pattern_dashboard.html  # 【核心】可视化看板 Dashboard
└── pipeline_summary.json         # 分析汇总 Summary
```

---

## 📊 看板示例 / Dashboard

运行后生成的 `fraud_pattern_dashboard.html` 是一个深色金融风控风格的看板，包含：

- **数据概览** — 账户数、记录数、入金总额
- **聚类概览** — 各模式分布占比
- **模式详情** — 每个涉案模式的特征画像、场景推测、风控规则建议
- **噪声分析** — 未归类的特殊行为账户

参考效果见 [examples/sample_output](examples/sample_output)。

---

## 📁 项目结构 / Project Structure

```
fraud-pattern-mining/
├── skill.json                    # openJiuwen 社区清单 Manifest
├── LICENSE                       # MIT 许可证
├── README.md                     # 本文件（中英双语）
├── CONTRIBUTING.md               # 贡献指南
├── requirements.txt              # Python 依赖
├── scripts/
│   └── pipeline.py               # 全流程命令行入口
├── src/
│   ├── __init__.py
│   ├── run.py                    # 【标准入口】run() 函数
│   ├── feature_extraction.py     # 特征解析与提取
│   ├── clustering.py             # HDBSCAN 聚类
│   └── dashboard.py              # 看板生成
├── docs/
│   ├── FEATURE_SPEC.md           # 特征规范
│   └── CLUSTER_TUNING.md         # 聚类调参指南
├── templates/
│   └── data_template.csv         # 数据模板
└── examples/
    └── sample_output/            # 示例输出
```

---

## ⚙️ 技术方案 / Architecture

```mermaid
flowchart LR
    A[黑样本交易数据] --> B[解析 feature_trade]
    B --> C[账户级特征聚合]
    C --> D[UMAP 降维]
    D --> E[HDBSCAN 聚类]
    E --> F[特征签名提取]
    F --> G1[可视化看板]
    F --> G2[风控规则建议]
```

| 模块 Module | 技术 Technology | 说明 Description |
|------------|----------------|-----------------|
| 特征提取 | Python + Pandas | 解析 60 维稀疏特征为 300+ 维账户特征 |
| 降维 | UMAP | 保持局部结构，降至 8~10 维 |
| 聚类 | HDBSCAN | 自动发现簇数，识别噪声点 |
| 看板 | HTML/CSS | 深色金融风控风格，零外部依赖 |

---

## 🧩 作为 Agent Skill 使用

本模块可作为 openJiuwen Agent 的 Skill 使用。agent-store 会自动识别 `skill.json` 中定义的 `entry_point` 和 `entry_function`，通过标准化的 `input_schema` 和 `output_schema` 进行调用。

### Skill 调用方式

```json
{
  "skill": "fraud-pattern-mining",
  "args": {
    "input_path": "/path/to/data.csv",
    "output_dir": "./output",
    "min_cluster_size": 5
  }
}
```

---

## 🤝 参与贡献 / Contributing

欢迎提交 Issue 和 Pull Request！

1. Fork 本仓库
2. 创建特性分支: `git checkout -b feature/my-feature`
3. 提交改动: `git commit -m 'feat: add ...'`
4. 推送分支: `git push origin feature/my-feature`
5. 提交 Pull Request

详见 [CONTRIBUTING.md](CONTRIBUTING.md)。

---

## 📄 许可证 / License

本项目基于 [MIT](LICENSE) 许可证开源。
