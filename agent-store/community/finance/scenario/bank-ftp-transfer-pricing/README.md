# bank-ftp-transfer-pricing — 银行 FTP 客户转移定价

| 中文名称 | 银行 FTP 客户转移定价             |
| ---- | ------------------------- |
| 英文名称 | bank-ftp-transfer-pricing |

> ⚠️ **重要声明**：本项目仅用于**教学演示与方法论科普**，全部业务数据均由代码**随机合成**，不含任何真实银行涉密生产数据。输出结果**不能直接用于真实银行业务**，不构成任何业务落地依据，不代表任何银行 FTP 业务标准。

银行内部资金转移定价（Funds Transfer Pricing, FTP）完整演示工具，覆盖「模拟负债/资产客户业务数据 → 构建收益率曲线 → 计算 FTP 价格 → 客户维度利差拆分与 EVA → 报表输出与可视化」的端到端闭环。

## 基本功能

- **模拟数据生成**：一键生成模拟存款/贷款客户与逐笔业务数据（金额、期限、合同利率、基准），支持随机种子复现
- **FTP 收益率曲线构建**：期限曲线 + 流动性/风险点差，支持升息/降息场景扰动
- **FTP 定价引擎**：期限匹配法与现金流拆分法两种主流定价方法
- **客户维度盈利分析**：客户 FTP 净损益、平均利差、EVA 拆分与高价值/亏损客户识别
- **报表与可视化**：Excel 报表、Markdown 分析报告、收益率曲线与盈利分布图表
- **Web 演示**：Flask 后端 + Web 前端，三步完成「生成数据 → 运行分析 → 查看结果」

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 银行资产负债管理（ALM）、财务与业务条线盈利分析人员，金融科技教学研究者 |
| 典型触发 | 需评估存款/贷款业务对净息差的真实贡献、制定客户分层定价策略 |
| 金融子域 | 资产负债管理 / 内部资金转移定价（FTP） |
| 输入 | 代码随机生成的模拟存贷业务数据（客户、金额、期限、利率） |
| 输出 | FTP 逐笔定价、客户利差与 EVA、Excel/Markdown 报表与 PNG 图表 |

## 本目录资产

| 子目录 | 状态 |
| --- | --- |
| `agent/` | 有内容（核心定价引擎 + 全流程 CLI） |
| `notebooks/` | 有内容（Jupyter 完整演示，开源核心展示入口） |
| `doc/` | 有内容（业务原理 / 算法说明 / 样例解读） |
| `testcase/` | 有内容（单元测试 + 端到端测试） |
| `dryrun/` | 有内容（Flask 后端 + Web 前端展示） |
| `dataset/` | 空（无需离线数据集，输入为代码随机生成的模拟数据） |
| `model/` | 空（无模型训练/微调产物） |
| `mcp/` | 空（未对接 MCP 协议） |
| `skills/` | 空 |
| `tools/` | 空（核心逻辑集成在 `agent/ftp_engine/` 中） |

## workshop 引用

- skill: 无
- mcp: 无
- tool: 无

本场景的定价引擎与模拟数据生成均为目录内自实现（`agent/ftp_engine/`），未引用 `workshop/` 下的 skill / mcp / tool 资产。

## 如何运行

```bash
# 1. 安装依赖
pip install -r requirements.txt

# 2. 运行完整流水线（生成模拟数据 → 建曲线 → FTP 定价 → 客户盈利 → 报表图表）
cd bank-ftp-transfer-pricing
python agent/run_pipeline.py

# 3. 打开 Jupyter 演示（推荐）
jupyter notebook notebooks/ftp_demo.ipynb

# 4. 启动 Web 演示（前端页面 + 后端服务）
cd dryrun
bash start.sh          # Windows 下执行 ./start.ps1
# 浏览器打开 http://localhost:5302
```

流水线输出将写入 `output/` 目录：模拟数据 CSV、FTP 逐笔定价 CSV、客户盈利汇总 CSV、Excel 报表、Markdown 分析报告与 PNG 图表。

## Web 演示（前端 + 后端）

`dryrun/` 提供「生成模拟数据 → 运行 FTP 分析 → 查看结果」的三步 Web 演示：

- **后端**：Flask（`dryrun/backend/app.py`），REST API 复用 `agent/ftp_engine/` 引擎。
- **前端**：Bootstrap 5 + 原生 JS（`dryrun/frontend/`），展示客户盈利卡片、收益率曲线图、场景翻转与 Markdown 报告。
- **端口**：默认 5302（可用 `.env` 覆盖，见 `dryrun/.env.example`）。

```bash
cd dryrun
pip install -r requirements.txt
bash start.sh                 # 或 PowerShell: ./start.ps1
# 访问 http://localhost:5302
```

API 概览与请求示例见 [dryrun/README.md](dryrun/README.md)。

## 核心业务逻辑

FTP 是银行内部业务部门与资金中心之间的**虚拟资金买卖价格**，用于把「利率风险」集中到资金中心管理，并**归因每个客户/每笔业务对银行净息差的真实贡献**。

| 方向 | 定义 | 利差公式 |
| --- | --- | --- |
| 负债端（存款） | 业务部门把资金「卖」给资金中心，获得 FTP 收入 | 负债利差 = FTP 负债价格 − 客户合同存款利率 |
| 资产端（贷款） | 业务部门向资金中心「买」入资金，付出 FTP 成本 | 资产利差 = 客户合同贷款利率 − FTP 资产价格 |

同一客户既有存款又有贷款时，聚合计算该客户整体 FTP 净损益、平均利差与 EVA，识别**高价值客户**与**消耗资本的亏损客户**。

本工程实现两种主流定价方法：

- **期限匹配法**（最常用）：按业务原始期限取曲线对应点，叠加业务点差（流动性溢价、风险点差）。
- **现金流拆分法**：分期还本付息业务，拆分每一笔现金流分别匹配 FTP 曲线后加权平均。

> 生产系统会增加期权调整、流动性溢价、监管参数、对接核心总账、海量性能优化等；本项目省略这些，聚焦 FTP 核心定价逻辑，详见 [doc/algorithm_spec.md](doc/algorithm_spec.md)。

## 目录结构

```
bank-ftp-transfer-pricing/
├── agent/
│   ├── run_pipeline.py          # 全流程 CLI 演示脚本
│   └── ftp_engine/
│       ├── data_generator.py    # 【核心】生成全套模拟银行业务数据
│       ├── curve_builder.py     # FTP 收益率曲线构建（期限、点差、场景扰动）
│       ├── ftp_calc.py          # 核心 FTP 定价引擎：期限匹配法 / 现金流拆分法
│       ├── customer_profit.py   # 客户层转移定价、客户利差、EVA 拆分
│       ├── scenario.py          # 升息 / 降息场景模拟
│       ├── report_export.py     # 输出 Excel、Markdown 分析报告
│       ├── visualizer.py        # 收益率曲线图、盈利分布直方图等
│       └── config.yaml          # 引擎配置
├── notebooks/
│   └── ftp_demo.ipynb           # Jupyter 完整演示全流程
├── doc/
│   ├── business_intro.md        # FTP 业务原理科普
│   ├── algorithm_spec.md        # 算法说明：期限匹配法、现金流法、点差调整
│   └── sample_result.md         # 模拟样例结果解读
├── testcase/                    # 单元测试 + 端到端测试
├── dryrun/                      # Web 演示（Flask 后端 + 前端）
│   ├── backend/                 # app.py（REST API）+ config.py
│   ├── frontend/                # index.html + app.js + core.css
│   ├── start.sh / start.ps1     # 一键启动脚本
│   └── requirements.txt         # Web 依赖
├── skills/                      # （空）
├── dataset/                     # （空）模拟数据运行时生成
├── model/  mcp/  tools/
├── README.md
├── requirements.txt
└── LICENSE                      # Apache 2.0
```

## 测试

```bash
pip install -r testcase/ut/requirements-dev.txt
python -m pytest testcase/ -v
```

## 开源避坑说明

- ❌ **绝不放任何真实银行样例数据、脱敏生产数据**——全部由代码随机生成模拟数据。
- ✅ 免责声明置于 README 头部与每个报表底部，明确「仅教育演示、不可用于生产」。
- ✅ 业务描述全部自行重写，不照搬任何银行内部文档文字。
- ✅ 只做内部转移定价计算，不模拟任何监管报送接口。

## 许可证

[Apache License 2.0](LICENSE)
