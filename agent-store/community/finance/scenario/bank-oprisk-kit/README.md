# bank-oprisk-kit · 操作风险计量开源课题


| 中文名称 | 操作风险计量开源课题      |
| ---- | --------------- |
| 英文名称 | bank-oprisk-kit |

基于 Python 的操作风险计量学习/研究工具库，对齐金监总局《银行保险机构操作风险管理办法》与《商业银行资本管理办法》框架，实现国内监管口径下操作风险计量的完整演示流程：**模拟数据生成 → 四大工具（LDC / RCSA / KRI / 情景分析）→ 监管资本（基本指标法 + 新标准法）→ 实验扩展（非监管）→ 报表可视化**。

> ## ⚠️ 合规声明（使用前必读）
>
> 1. **全部使用模拟数据集，不接入真实生产数据**；
> 2. **不可直接用于银行生产合规**；
> 3. **只做国内监管框架，不实现旧 AMA 高级计量法**；
> 4. **面向学习、研究、演示**；
> 5. **Logistic 回归 / 评分模型明确说明不能替代监管资本计量**；
> 6. **代码库不包含任何真实金融机构敏感数据**。

---

## 基本功能
- **pydantic 数据契约**：输入数据用 pydantic `BaseModel` 强校验（枚举、区间、正数约束）。
- **四大风险工具**：损失数据收集（LDC）、风险与控制自评估（RCSA）、关键风险指标（KRI）、情景分析（蒙特卡洛）。
- **监管资本计量**：基本指标法（BIA）`K = avg(GI⁺) × α`；新标准法（TSA）`ORC = BIC × ILM`，逐步产出 `BI = ILDC + SC + FC`、BIC 分档、`ILM = ln(e−1+(LC/BIC)^0.8)` 中间量。
- **实验扩展（非监管）**：Logistic 回归评分、z-score / IQR 异常检测。
- **Web 演示**：Flask 前后端 + 方法论 wiki + 8 步计算中间过程 trace + 报表下载（Markdown / Excel / CSV / PNG）。
- **测试与工程化**：pytest 单元 + 端到端测试、tox、pre-commit、fcc 代码检查自检。

## 快速开始

### 1. 安装依赖

```bash
pip install -r requirements.txt
```

### 2. 命令行全流程

```bash
python agent/run_pipeline.py
```

执行 8 个步骤，在 `output/` 产出 CSV / Markdown / Excel / PNG。

### 3. Web 演示

```bash
cd dryrun
python backend/app.py
# 浏览器访问 http://127.0.0.1:5303/（方法论 wiki 见 /wiki）
```

### 4. 测试

```bash
pytest testcase/
```

## 目录结构

```
bank-oprisk-kit/
├── agent/
│   ├── oprisk_engine/           # 核心引擎
│   │   ├── schemas.py           # pydantic 数据契约
│   │   ├── data_generator.py    # 模拟数据生成
│   │   ├── ldc.py               # 损失数据收集 LDC
│   │   ├── rcsa.py              # 风险与控制自评估 RCSA
│   │   ├── kri.py               # 关键风险指标 KRI
│   │   ├── scenario_analysis.py # 情景分析（蒙特卡洛）
│   │   ├── capital.py           # 基本指标法 + 新标准法
│   │   ├── experimental.py      # Logistic / 异常检测（非监管）
│   │   ├── report_export.py     # 报表导出
│   │   └── visualizer.py        # 可视化
│   └── run_pipeline.py          # CLI 全流程
├── dryrun/                      # Web 演示（Flask 前后端 + wiki）
├── testcase/{ut,e2e}/           # 单元 + 端到端测试
├── doc/                         # 业务介绍 / 算法规格 / 样例结果
├── notebooks/oprisk_demo.ipynb  # Jupyter 演示
└── pyproject.toml / requirements.txt / tox.ini / .pre-commit-config.yaml
```

## 领域设计

**7 类损失事件**：内部欺诈 / 外部欺诈 / 就业制度和工作场所安全 / 客户产品与业务活动 / 实物资产损坏 / 业务中断与系统故障 / 执行交割与流程管理。

**8 条业务条线**：公司金融 / 交易和销售 / 零售银行 / 商业银行 / 支付和结算 / 代理服务 / 资产管理 / 零售经纪。

## 监管资本公式（教学简化口径）

| 方法 | 公式 |
|------|------|
| 基本指标法 BIA | `K = avg(max(GIᵢ,0)) × α`，α=15% |
| 新标准法 TSA | `ORC = BIC × ILM` |
| 业务指标 | `BI = ILDC + SC + FC` |
| ILDC | `min(\|II\|, 2.25%·\|IĪ\|) + min(\|FD\|, 2.25%·\|FD̄\|) + 其他营业收入` |
| SC | `3% · max(\|手续费净收入\|, 1.5%·\|手续费̄\|)` |
| FC | `12% · (\|交易账簿净损益\| + \|银行账簿净损益\|)` |
| ILM | `ln(e − 1 + (LC/BIC)^0.8)`，`LC = 15 × 平均年度损失` |

> 人民币示意分档（12%/15%/18%）与 LC 用 15 倍均为**教学简化**，非监管阈值，详见 [doc/algorithm_spec.md](doc/algorithm_spec.md)。

## 文档

- [业务介绍](doc/business_intro.md)
- [算法规格](doc/algorithm_spec.md)
- [样例结果](doc/sample_result.md)
- [方法论 Wiki](dryrun/frontend/wiki.html)

## 代码检查（fcc）

金融仓规自检：

```bash
fcc scan --path . --mode changed --report .finance-code-check-report.md
```

## License

Apache License 2.0，详见 [LICENSE](LICENSE)。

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
