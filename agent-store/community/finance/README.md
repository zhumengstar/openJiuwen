# finance — 金融行业 Agent 解决方案

本目录按**业务场景**与**可复用能力**组织资产：业务方案在 `scenario/`，精品 Skill / MCP / Tool 与 Agent 构建系统在 `workshop/`（构建系统在 `workshop/builder/`）。

**Agent 实现只放在 `scenario/<场景>/agent/`，禁止在 `finance/` 顶层再建 `agent/`。**

## 目录结构

```
finance/
├── scenario/
│   ├── _scenario_template/   # 场景骨架（含 dryrun、agent 文档模板）
│   └── <场景名>/
│       ├── README.md
│       ├── dryrun/           # 可运行样板（可空）
│       ├── agent/            # Agent 实现（可空）
│       ├── skills/ mcp/ tools/   # 多为 *.ref.yaml → workshop
│       └── dataset/ model/ doc/ testcase/
├── workshop/
│   ├── skills/_skill_template/
│   ├── mcp/_mcp_template/
│   ├── tools/_tools_template/
│   ├── skills/  mcp/  tools/
│   └── builder/
│       └── <builder-name>/
```

## 资产关系

```
scenario/*/dryrun  ──引用──► 同场景 agent
scenario/*/skills|mcp|tools  ──*.ref.yaml──► workshop/*
scenario/*/builder  ──引用──► workshop/builder/*
```

- Skill / MCP / Tool **精品真源**只在 `workshop/` 维护一份
- 无明确场景归属的能力件留在 `workshop/`，不硬建场景
- 场景允许残缺（仅 agent / 仅 dryrun）；空子目录合法（可用 `.gitkeep`）

---

## README 文档规范

每个资产 README 须包含 **文档标题** 与 **名称表**：

| 部分 | 语言 | 说明 |
|------|------|------|
| 文档标题 | 中文 | 与名称表「中文名称」一致 |
| 名称表 · 中文名称 | 中文 | 业务名 + 中文类型后缀 |
| 名称表 · 英文名称 | 英文 | 业务名 + 英文类型后缀（短横线，如 `bond-assistant-agent`） |

中英文都是「业务名 + 类型后缀」，分列书写，互不混写。场景根目录无类型后缀；场景下的可运行样板、智能体须加后缀。

### 各类资产类型命名举例

下表仅为命名格式示例，**非已入库资产**。

| 资产类型 | 英文名称（示例） | 中文名称（示例） |
|----------|------------------|------------------|
| 场景 / scenario | `bond-assistant` | 债券报价助手 |
| 可运行样板 / dryrun | `bond-assistant-dryrun` | 债券报价助手可运行样板 |
| 智能体 / agent | `bond-assistant-agent` | 债券报价助手智能体 |
| 技能 / skill | `bond-quote-parse` | 债券群聊报价解析技能 |
| 技能组合包 / skill-pack | `smart-audit` | 智能审核技能组合包 |
| 协议服务 / mcp | `bond-quote-parse` | 债券报价解析协议服务 |
| 工具 / tool | `auto-eval-tool` | 模镜大模型自动评测工具 |

单资产 README / SKILL 的名称表统一为「第一列标签、第二列值」：

```markdown
| 中文名称 | 债券报价助手智能体 |
| -------- | ------------------ |
| 英文名称 | bond-assistant-agent |
```

清单类 README（一张表列出多个资产）仍用「英文名称 | 中文名称」表头横排。

Skill 的 `SKILL.md` 另在文件头 YAML 中填写 `name`（英文名称）与 `zh_name`（中文名称），取值与名称表一致。

模板见各 `_*_template`。

---

## 当前资产清单

下列与各子目录实际文件夹一致（模板 `_*/` 不计）。分类明细以各大类根 README 为准。

### 场景（scenario）— 33 个

完整清单见 [`scenario/README.md`](scenario/README.md)。

| 英文名称 | 中文名称 |
|----------|----------|
| `aml-case-assistant` | 反洗钱案例研判助手 |
| `asset-custody-reconciliation-scene-demo` | 资产托管对账场景演示 |
| `bank-ftp-transfer-pricing` | 银行 FTP 客户转移定价 |
| `bank-liqrisk-kit` | 流动性风险计量开源课题 |
| `bank-mktrisk-kit` | 市场风险计量开源课题 |
| `bank-oprisk-kit` | 操作风险计量开源课题 |
| `bond-assistant` | 债券报价助手 |
| `broker-suitability-desk` | 证券经纪适当性工作台 |
| `corporate-credit-demo` | AI 原生对公信贷系统 |
| `credit-case-agent` | 信贷案件智能体 |
| `customer-facing` | 面客智能体 |
| `customer-profile` | 客户画像 |
| `debt-risk-logistic-model` | 债项信用风险评估 |
| `entity-risk-logistic-model` | 主体违约风险评估引擎 |
| `financial-app-risk-governance` | 金融AI应用风险治理场景 |
| `fintable-extract` | 财报目录提取 |
| `ib-disclosure-assistant` | 投行信息披露助手 |
| `intelligent-training-coach` | 智能陪练 |
| `marketing-assistant` | 营销助手 |
| `mobile-bank` | 手机银行 |
| `post-loan-risk-eval-agent` | 企业贷后风险评估智能体 |
| `privatebank-ai-advisor` | 私银AI决策协同 |
| `privatebank-genrec` | 私银生成式推荐 |
| `quant-factor-mining` | 量化因子挖掘 |
| `question_chain_visualization` | 问题链可视化 |
| `research-compliance-desk` | 研报合规审阅台 |
| `risk-llm-coach` | 银行风控智能交互编排 |
| `sec-qa-prompt-opt-kit` | 证券 QA 提示词优化工具 |
| `smart-audit` | 智能审核 |
| `smart-research` | 金融专业报告生成与核验（FRC） |
| `stock-risk-assessment` | 股票池组合风险评估 |
| `trade-finance-doc-check` | 贸易融资单据审单助手 |
| `wealthpilot` | 财富客户经理助手 |

### Skills（workshop/skills）— 26 个目录 / 89 叶子

完整分类清单见 [`workshop/skills/README.md`](workshop/skills/README.md)。

### MCP（workshop/mcp）— 1 个

完整说明见 [`workshop/mcp/README.md`](workshop/mcp/README.md)。

| 英文名称 | 中文名称 |
|----------|----------|
| `wealth-mcp` | 财富数据协议服务 |

### Tools（workshop/tools）

完整说明见 [`workshop/tools/README.md`](workshop/tools/README.md)。

### Builder（workshop/builder）— 5 个

完整说明见 [`workshop/builder/README.md`](workshop/builder/README.md)。

| 英文名称 | 中文名称 |
|----------|----------|
| `base` | 金融 Builder 公共基础能力 |
| `dialogue-management-builder` | 银行外呼对话管理概念机 |
| `intent-agent-builder` | 意图智能体构建器 |
| `scheduling-agent-builder` | 日程智能体构建器 |
| `task-discovery-agent-builder` | 多源检索与知识图谱概念机 |

---

## 如何开发一类资产（基于文件夹模板）

所有新资产都应**先复制对应 `_*_template`，再改名填写**，不要从空白目录手搭结构。

| 你要做的事 | 复制模板 | 目标路径 | 必填文档 |
|------------|----------|----------|----------|
| 新建业务场景 | [`scenario/_scenario_template/`](scenario/_scenario_template/) | `scenario/<scenario-name>/` | 根 `README.md` |
| 补可运行样板 | 模板内 `dryrun/` | `scenario/<scenario-name>/dryrun/` | 有内容时 `dryrun/README.md` |
| 补 Agent 实现 | 模板内 `agent/` | `scenario/<scenario-name>/agent/` | 有内容时 `agent/README.md`；建议 `metadata.json` |
| 新建原子 Skill | [`workshop/skills/_skill_template/`](workshop/skills/_skill_template/) | `workshop/skills/<skill-name>/` | `SKILL.md` |
| 新建 Skill 组合包 | 同上（保留根 `README.md` + 复制 `_sub_skill_example/`） | `workshop/skills/<skill-pack-name>/` | 根 `README.md` + 每个子目录 `SKILL.md` |
| 新建 MCP | [`workshop/mcp/_mcp_template/`](workshop/mcp/_mcp_template/) | `workshop/mcp/<mcp-name>/` | `README.md` |
| 新建 Tool | [`workshop/tools/_tools_template/`](workshop/tools/_tools_template/) | `workshop/tools/<tool-name>/` | `README.md` |

### 推荐步骤

1. **选类型**：场景方案 → `scenario`；可复用能力 → `workshop/{skills,mcp,tools}`；构建器 → `workshop/builder`
2. **复制模板**：整目录复制 `_*_template`，目录名改为英文短横线标识（如 `bond-assistant`）
3. **填文档**：按模板填写文档标题与名称表（见上文「README 文档规范」）；删掉模板提示块
4. **接依赖**：场景内对精品能力用 `*.ref.yaml` 指向 `workshop/`，**不要**在场景里长期保留实现副本
5. **登记清单**：更新本文「当前资产清单」，并更新 `workshop/skills|mcp|tools/README.md`
6. **安全**：密钥只进 `.env`（提交 `.env.example`）；语料脱敏

### 命令示例（Windows PowerShell）

```powershell
# 新建场景
Copy-Item -Recurse community\finance\scenario\_scenario_template `
  community\finance\scenario\my-scenario

# 新建原子 Skill（可删掉 README.md 与 _sub_skill_example，只留 SKILL.md）
Copy-Item -Recurse community\finance\workshop\skills\_skill_template `
  community\finance\workshop\skills\my-skill

# 新建 MCP / Tool
Copy-Item -Recurse community\finance\workshop\mcp\_mcp_template `
  community\finance\workshop\mcp\my-mcp
Copy-Item -Recurse community\finance\workshop\tools\_tools_template `
  community\finance\workshop\tools\my-tool
```

---

## 贡献约定

1. 新业务样板进 `scenario/<场景>/`，可复用能力进 `workshop/`，Agent 构建系统进 `workshop/builder/`
2. 每个场景根目录必须有 `README.md`；`dryrun` / `agent` 有实质内容时必须有各自 `README.md`
3. `workshop/{skills,mcp,tools}` 资产清单写在各自目录的 `README.md` 中，并同步维护本文清单
4. 敏感信息只放 `.env.example`，禁止提交密钥
5. 遵循仓库 [贡献指南](../../CONTRIBUTING.md) 与 [Agent 指南](../../AGENT_GUIDELINES.md)
