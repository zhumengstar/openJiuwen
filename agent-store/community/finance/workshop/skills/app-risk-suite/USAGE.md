# 银行保险AI应用风险分级技能组合包 — 使用文档

> 本文档介绍 `app-risk-suite` 组合包的 8 个子 Skill 的使用方法、命令行调用示例和典型工作流。

## 目录

- [环境准备](#环境准备)
- [快速开始](#快速开始)
- [子 Skill 详解](#子-skill-详解)
  - [1. app-risk-classify — AI应用风险定级](#1-app-risk-classify--ai应用风险定级)
  - [2. app-risk-batch-assess — 批量应用评估](#2-app-risk-batch-assess--批量应用评估)
  - [3. app-risk-report-export — 监管报表导出](#3-app-risk-report-export--监管报表导出)
  - [4. app-risk-control-query — 管控矩阵查询](#4-app-risk-control-query--管控矩阵查询)
  - [5. app-risk-heatmap — 风险热力矩阵](#5-app-risk-heatmap--风险热力矩阵)
  - [6. app-risk-case-lookup — 案例参考查询](#6-app-risk-case-lookup--案例参考查询)
  - [7. app-risk-dimension-guide — 五维评估指引](#7-app-risk-dimension-guide--五维评估指引)
  - [8. app-risk-gap-analysis — 定级差异分析](#8-app-risk-gap-analysis--定级差异分析)
- [典型工作流](#典型工作流)
- [输入输出格式](#输入输出格式)

---

## 环境准备

### 依赖安装

```bash
pip install pyyaml openpyxl
```

### 目录约定

```
app-risk-suite/
├── references/          # 共享配置（3个YAML）
│   ├── dimensions.yaml
│   ├── control_matrix.yaml
│   └── known_cases.yaml
├── app-risk-classify/
│   └── scripts/classify.py
├── app-risk-batch-assess/
│   └── scripts/batch_assess.py
├── ...（其他6个子Skill）
└── examples/            # 示例文件
```

所有脚本默认从 `../../references/` 目录加载配置文件，也可通过 `--config` 参数指定自定义路径。

---

## 快速开始

```bash
# 1. 单应用风险定级
python app-risk-classify/scripts/classify.py \
  --name "智能投顾系统" --scenario L3 --scale L2 --impact L3 --dependency L3 --complexity L3

# 2. 查询高风险管控要求
python app-risk-control-query/scripts/query_control.py --level 高风险

# 3. 查找相似案例
python app-risk-case-lookup/scripts/case_lookup.py --keyword "信贷"

# 4. 批量评估
python app-risk-batch-assess/scripts/batch_assess.py --file examples/batch_input.csv

# 5. 五维评估指引
python app-risk-dimension-guide/scripts/dimension_guide.py \
  --description "面向客户的智能投顾系统，管理千万级用户资产"

# 6. 差异分析
python app-risk-gap-analysis/scripts/gap_analysis.py

# 7. 热力矩阵
python app-risk-heatmap/scripts/generate_heatmap.py --apps examples/apps_list.json

# 8. 导出监管报表
python app-risk-report-export/scripts/export_report.py \
  --apps examples/apps_list.json --cover examples/cover_info.json --output report.xlsx
```

---

## 子 Skill 详解

### 1. app-risk-classify — AI应用风险定级

输入五维等级，输出四级风险判定结果。

**命令行调用：**

```bash
python scripts/classify.py \
  --name "大额资金转账交易" \
  --scenario L3 --scale L2 --impact L3 \
  --dependency L3 --complexity L3
```

**stdin JSON 调用：**

```bash
echo '{"name":"大额资金转账交易","dims":{"scenario":"L3","scale":"L2","impact":"L3","dependency":"L3","complexity":"L3"}}' \
  | python scripts/classify.py --json
```

**输出示例：**

```json
{
  "name": "大额资金转账交易",
  "level": "高风险",
  "trace": [
    {"rule": "高风险", "cond1": true, "cond2": true,
     "d1": "前三类中L3数量=2（需≥2），L2+数量=3（需=3）",
     "d2": "模型依赖度=3（需≥3），模型复杂度=3（需≥3）"}
  ],
  "radar_data": {
    "values": [3, 2, 3, 3, 3],
    "indicators": [{"name": "业务场景", "max": 3.4, "min": 0}, ...]
  }
}
```

**参数说明：**

| 参数 | 必填 | 说明 |
|------|------|------|
| `--name` | 是 | 应用名称 |
| `--scenario` | 是 | 业务场景重要性：L1/L2/L3 |
| `--scale` | 是 | 应用规模：L1/L2/L3 |
| `--impact` | 是 | 对客影响度：L1/L2/L3 |
| `--dependency` | 是 | 模型依赖度：L1/L2/L3 |
| `--complexity` | 是 | 模型复杂度：L1/L2/L3 |
| `--config` | 否 | 自定义 dimensions.yaml 路径 |
| `--json` | 否 | 从 stdin 读取 JSON 输入 |

---

### 2. app-risk-batch-assess — 批量应用评估

批量导入应用清单，自动执行风险分级。

**CSV 格式调用：**

```bash
python scripts/batch_assess.py --file examples/batch_input.csv
```

**Excel 格式调用：**

```bash
python scripts/batch_assess.py --file examples/batch_input.xlsx
```

**JSON 格式调用：**

```bash
python scripts/batch_assess.py --file examples/batch_input.json
```

**输出示例：**

```json
{
  "results": [
    {"name": "智能投顾系统", "dims": {"scenario": "L3", ...}, "risk_level": "高风险"},
    {"name": "智能审批助手", "dims": {"scenario": "L2", ...}, "risk_level": "中高风险"},
    {"name": "文档摘要生成", "dims": {"scenario": "L1", ...}, "risk_level": "低风险"}
  ],
  "summary": {
    "counts": {"高风险": 1, "中高风险": 1, "中风险": 0, "低风险": 1},
    "total": 3,
    "percentages": {"高风险": 33.3, "中高风险": 33.3, "中风险": 0.0, "低风险": 33.3}
  },
  "errors": []
}
```

**输入文件格式：**

| 格式 | 说明 |
|------|------|
| CSV | 第一行表头跳过，每行6列：名称,scenario,scale,impact,dependency,complexity |
| Excel | 同 CSV 格式，第一个工作表 |
| JSON | 数组格式，每个元素含 `name` 和 `dims` 字段 |

---

### 3. app-risk-report-export — 监管报表导出

根据应用评估数据生成 6 工作表 Excel 监管报送报表。

**调用：**

```bash
python scripts/export_report.py \
  --apps examples/apps_list.json \
  --cover examples/cover_info.json \
  --output report.xlsx
```

**生成的 6 个工作表：**

| 工作表 | 内容 |
|--------|------|
| 封面 | 机构信息（8项）+ 报送内容概览 |
| 监管报送矩阵 | 应用清单、五维等级、风险等级、管控要求 |
| 五维打分明细 | 每个应用的五大风险因素等级与定义 |
| 风险分级判定 | 四级规则判定过程（含满足/不满足标注） |
| 风险管控矩阵 | 四级风险等级对应的上线前/上线后管控要求 |
| 风险等级统计 | 各等级数量、占比、管控要点 |

**参数说明：**

| 参数 | 必填 | 说明 |
|------|------|------|
| `--apps` | 是 | 应用列表 JSON 文件路径 |
| `--cover` | 是 | 封面信息 JSON 文件路径 |
| `--output` | 否 | 输出文件路径，默认 `report.xlsx` |

---

### 4. app-risk-control-query — 管控矩阵查询

根据风险等级查询管控要求。

**查询单个等级：**

```bash
python scripts/query_control.py --level 高风险
```

**查询全部四级：**

```bash
python scripts/query_control.py
```

**输出示例（高风险）：**

```json
{
  "level": "高风险",
  "color": "#c0392b",
  "pre_controls": [
    "建立高风险人工智能应用管理机制，按要求向金融监管总局或其派出机构报告。",
    "应遵循监管部门要求完成备案。",
    "根据监管要求，开展准入安全测评。",
    "从严落实人工智能应用全生命周期安全管理研发阶段及部署阶段安全管理要求。",
    "制定应急预案：形成具体应急响应措施，明确紧急停用及模型退出条件，建立备用系统或人工替代流程。"
  ],
  "post_controls": [
    "根据监管要求，开展验收安全测评。",
    "在高风险人工智能应用的关键流程环节需建立人工监督和干预机制。",
    "参照应急预案，定期开展应急培训和应急演练。",
    "从严落实人工智能应用全周期安全管理运营阶段及下线阶段安全管理要求。"
  ]
}
```

---

### 5. app-risk-heatmap — 风险热力矩阵

根据应用列表生成四级风险分布热力矩阵数据。

**调用：**

```bash
python scripts/generate_heatmap.py --apps examples/apps_list.json
```

**输出示例：**

```json
{
  "matrix": [
    {"level": "高风险", "count": 1, "color": "#c0392b", "apps": ["测试应用"]},
    {"level": "中高风险", "count": 0, "color": "#e67e22", "apps": []},
    {"level": "中风险", "count": 0, "color": "#d4a017", "apps": []},
    {"level": "低风险", "count": 0, "color": "#27ae60", "apps": []}
  ],
  "stats": {
    "counts": {"高风险": 1, "中高风险": 0, "中风险": 0, "低风险": 0},
    "total": 1,
    "percentages": {"高风险": 100.0, "中高风险": 0.0, "中风险": 0.0, "低风险": 0.0}
  },
  "radar_data": {
    "values": [3.0, 2.0, 3.0, 3.0, 3.0],
    "indicators": [{"name": "业务场景", "max": 3, "min": 0}, ...]
  }
}
```

---

### 6. app-risk-case-lookup — 案例参考查询

检索 22 条行业典型案例库。

**按关键词检索：**

```bash
python scripts/case_lookup.py --keyword "信贷"
```

**按风险等级筛选：**

```bash
python scripts/case_lookup.py --level 高风险
```

**按维度组合筛选：**

```bash
python scripts/case_lookup.py --dimension scenario=L3 --dimension dependency=L3
```

**返回全部案例：**

```bash
python scripts/case_lookup.py
```

**输出示例：**

```json
{
  "cases": [
    {
      "name": "大额信贷审批",
      "dims": {"scenario": "L3", "scale": "L2", "impact": "L3", "dependency": "L3", "complexity": "L3"},
      "official": "高风险",
      "computed": "高风险",
      "source": "known"
    }
  ],
  "total": 1
}
```

---

### 7. app-risk-dimension-guide — 五维评估指引

根据应用描述推荐五维风险等级。

**调用：**

```bash
python scripts/dimension_guide.py \
  --description "面向客户的智能投顾系统，管理千万级用户资产，大模型自动执行交易"
```

**输出示例：**

```json
{
  "recommendation": {
    "scenario": "L3",
    "scale": "L3",
    "impact": "L2",
    "dependency": "L3",
    "complexity": "L3"
  },
  "rationale": {
    "scenario": "[核心业务] 银行业保险业核心业务场景，直接关乎金融市场稳定...",
    "scale": "[大规模] 注册用户数≥5000万户 或 月活≥1000万户...",
    "impact": "[中等影响] 涉及机构重要业务决策...",
    "dependency": "[完全依赖] 模型独立完成业务决策并直接执行...",
    "complexity": "[生成式大模型] 基于大量数据训练，复杂计算架构..."
  },
  "hints": {
    "scenario": "评估业务场景在银保价值链中的关键程度",
    "scale": "评估覆盖用户规模数量及占比（遵循从严原则）",
    "impact": "评估故障/异常对客户核心权益、隐私及舆情的影响",
    "dependency": "衡量业务决策对模型输出结果的依赖程度",
    "complexity": "评估模型算法结构、参数规模等复杂程度"
  }
}
```

**关键词匹配规则：**

| 维度 | L3 关键词 | L2 关键词 | L1 关键词 |
|------|----------|----------|----------|
| 业务场景 | 核心/交易/资金 | 非核心/辅助/内部 | 办公/文档 |
| 应用规模 | 千万/亿/大规模/5000万 | 百万/中 | 小/内部 |
| 对客影响 | 核心/重大/损失/隐私 | 重要/投诉 | 轻微/个别 |
| 模型依赖 | 自动/无人/完全依赖/直接执行 | 辅助/建议/确认 | 洞察/参考/验证 |
| 模型复杂 | 大模型/生成式/GPT | 深度学习/神经网络 | 统计/传统 |

---

### 8. app-risk-gap-analysis — 定级差异分析

对比文档定级（official）与规则计算定级（computed）。

**使用内置案例库分析：**

```bash
python scripts/gap_analysis.py
```

**使用自定义应用列表分析：**

```bash
python scripts/gap_analysis.py --apps examples/apps_list.json
```

**输出示例：**

```json
{
  "gaps": [
    {
      "name": "小额资金交易",
      "official": "高风险",
      "computed": "中高风险",
      "reason": "前三类 L3 数量=1（需≥2）或 L2+数量=3（需=3）未满足高风险条件1"
    }
  ],
  "summary": {
    "total_gaps": 1,
    "total_compared": 22,
    "gap_rate": 0.0455,
    "by_level": {"高风险→中高风险": 1}
  },
  "suggestions": [
    "存在 1 例文档定级(高风险)高于规则定级(中高风险)，建议关注相关场景的规则条件是否过严"
  ]
}
```

---

## 典型工作流

### 工作流 1：新应用上线评估

```
1. 五维评估指引 → 推荐等级
   python app-risk-dimension-guide/scripts/dimension_guide.py --description "..."

2. 案例对标 → 查找相似案例
   python app-risk-case-lookup/scripts/case_lookup.py --keyword "..."

3. 风险定级 → 输出判定结果
   python app-risk-classify/scripts/classify.py --name "..." --scenario L3 ...

4. 管控查询 → 获取管控要求
   python app-risk-control-query/scripts/query_control.py --level 高风险
```

### 工作流 2：年度合规自查

```
1. 批量评估 → 导入存量应用清单
   python app-risk-batch-assess/scripts/batch_assess.py --file apps.csv

2. 热力矩阵 → 生成风险分布全景
   python app-risk-heatmap/scripts/generate_heatmap.py --apps apps.json

3. 差异分析 → 检查定级一致性
   python app-risk-gap-analysis/scripts/gap_analysis.py

4. 报表导出 → 生成监管报送 Excel
   python app-risk-report-export/scripts/export_report.py --apps apps.json --cover cover.json
```

---

## 输入输出格式

### 应用列表 JSON 格式

```json
[
  {
    "name": "智能投顾系统",
    "dims": {
      "scenario": "L3",
      "scale": "L2",
      "impact": "L3",
      "dependency": "L3",
      "complexity": "L3"
    }
  },
  {
    "name": "智能审批助手",
    "dims": {
      "scenario": "L2",
      "scale": "L3",
      "impact": "L2",
      "dependency": "L2",
      "complexity": "L3"
    }
  }
]
```

### 封面信息 JSON 格式

```json
{
  "org_name": "示例银行",
  "credit_code": "91100000000000000X",
  "report_period": "2026年度",
  "submit_date": "2026-09-29",
  "contact_person": "联系人甲",
  "contact_phone": "138****0000",
  "leader_sign": "经理甲",
  "regulator_contact": "员工甲"
}
```

### 五维等级说明

| 维度 | L1（低风险因素） | L2（中风险因素） | L3（高风险因素） |
|------|-----------------|-----------------|-----------------|
| 业务场景重要性 | 内部办公 | 非核心业务 | 核心业务 |
| 应用规模 | 小规模 | 中规模 | 大规模 |
| 对客影响度 | 轻微影响 | 中等影响 | 重大影响 |
| 模型依赖度 | 轻度依赖 | 中度依赖 | 完全依赖 |
| 模型复杂度 | 统计机器学习 | 传统深度学习 | 生成式大模型 |

### 四级风险判定规则

| 等级 | 条件1（前三类） | 条件2（模型两类） |
|------|----------------|-----------------|
| 高风险 | 两类达L3且另一类≥L2 | 模型依赖与复杂度均达L3 |
| 中高风险 | 一类达L3且另两类≥L2 | 模型两类中一类达L3且另一类≥L2 |
| 中风险 | 两类≥L2 | 模型两类均≥L2 或 一类达L3 |
| 低风险 | 兜底等级 | 兜底等级 |
