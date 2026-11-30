# skills - 场景技能索引

| 中文名称 | 信贷案件技能集 |
| ---- | ------- |
| 英文名称 | credit-case-agent-skills |

本目录为场景级**技能索引位**，只维护索引，不重复存放技能副本。15 个技能的精品真源位于 [`../dryrun/backend/skills/`](../dryrun/backend/skills/)（本仓库对应 `backend/skills/`），运行时由 OpenJiuwen `SkillUseRail` 按需加载。

## 技能清单

| 英文名称 | 中文名称 | 持有方 | 用途 |
| ---- | ---- | --- | --- |
| `cashflow-analysis` | 现金流分析技能 | dryrun/backend | 调取本案对公账户流水，输出经营现金流趋势、大额异动明细、回款账期与归集率，并给出期末现金对短期债务的覆盖判断 |
| `collateral-check` | 押品核查技能 | dryrun/backend | 核查本案押品清单、评估价值、抵押率与权证状态，识别重复抵押，用于担保覆盖评估 |
| `contract-read` | 合同审阅技能 | dryrun/backend | 审阅本案授信合同与平台合作协议的关键条款、财务承诺与违约事项，识别已触发或临界违约 |
| `credit-report` | 征信报告技能 | dryrun/backend | 调取本案人行征信报告，输出主体评级、24 个月逾期记录、对外担保与账户冻结状态 |
| `financial-analysis` | 财务分析技能 | dryrun/backend | 解析本案近三年财务数据，评估收入质量、现金流匹配与周转效率，支持增长质量分析与增值税申报口径交叉核对 |
| `list-cases` | 案件清单技能 | dryrun/backend | 列出智能体持有的信贷案件清单，含阶段、风险版本与等级，作为每次调查的起点 |
| `litigation-check` | 涉诉核查技能 | dryrun/backend | 查询本案司法涉诉记录，输出未结诉讼清单、标的占授信比例与账户冻结核实结果 |
| `memory-recall` | 记忆召回技能 | dryrun/backend | 召回本案语义记忆与跨案参考线索；跨案条目带 caseId 标记，仅作参考 |
| `memory-save` | 记忆沉淀技能 | dryrun/backend | 把本案调查经验、已验证事实或结论沉淀到 openJiuwen 语义记忆，供后续周期召回 |
| `policy-check` | 政策合规检查技能 | dryrun/backend | 检查本案行业投向分类、未结监管处罚与绿色信贷合规状态 |
| `record-finding` | 记录 Finding 技能 | dryrun/backend | 把调查结论固化为结构化 Finding，关联假设与证据，允许保留待核事项 |
| `related-party` | 关联交易核查技能 | dryrun/backend | 核查本案关联往来余额、对外担保、互保圈与上下游结构，识别资金体外占用与关联传染风险 |
| `repayment-capacity` | 偿债能力测算技能 | dryrun/backend | 测算本案 EBITDA、利息保障倍数、现金短债比与下一期还款覆盖缺口 |
| `submit-anomaly` | 提交异常技能 | dryrun/backend | 把调查中发现的异常提交为结构化对象，经证据引用校验后进入权威库 |
| `submit-hypothesis` | 提交假设技能 | dryrun/backend | 把待验证判断提交为可证伪的结构化假设（状态 pending），供后续定向核实引用 |

## 规范说明

- 每个技能为自包含目录：`SKILL.md` + `scripts/` + 可选 `references/`、`assets/`
- `SKILL.md` frontmatter 使用标准字段：`name`、`description`、`metadata`；中文名写入 `metadata.zh_name`
- 运行时通过 OpenJiuwen `SkillUseRail` 渐进加载：系统提示只放技能目录，正文按需读取
- 技能可用的工具交集由 Skill 声明与平台工具合同共同决定，声明不自动授予运行权限

## 真源与约定

| 项 | 说明 |
|----|------|
| 声明真源 | [`../dryrun/backend/skills/<name>/SKILL.md`](../dryrun/backend/skills/)（本仓库 `backend/skills/<name>/SKILL.md`） |
| 执行真源 | [`../dryrun/backend/skills.py`](../dryrun/backend/skills.py)（确定性实现）+ [`../dryrun/backend/agent.py`](../dryrun/backend/agent.py)（工具绑定与子代理委派） |
| 本目录定位 | 仅索引；不存放副本，避免产生第二份真源 |
| 是否入 workshop | 否。15 个技能均绑定本场景证据/假设/状态/审计链，脱离 `dryrun/` 无法运行 |
| 是否放 `*.ref.yaml` | 已放置 [`credit-case-agent-skills.ref.yaml`](credit-case-agent-skills.ref.yaml)：显式声明 `no-external-ref`（无 workshop 外引），与 `customer-profile` 场景同模式 |

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| 技能真源 | [`../dryrun/backend/skills/`](../dryrun/backend/skills/) |
| 规范校验 | 项目根 `scripts/smoke_skill_spec.py`（S1～S11） |
