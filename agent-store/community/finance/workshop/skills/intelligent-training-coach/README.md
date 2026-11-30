# 智能陪练技能组合包

| 中文名称 | 智能陪练技能组合包           |
| ---- | ---------------------- |
| 英文名称 | intelligent-training-coach |

智能陪练Skill，包含1 编排器 + 4 子技能，覆盖保险/银行/券商销售培训的模拟对练（涵盖①约访→②寒暄→③事实发现→④产服讲解→⑤异议处理→⑥成交）、话术推荐、异议处理、陪练点评、对练产品入库工作流。


## 基本功能

- **陪练编排**：`ai-coach-practice-master` 驱动 6 阶段状态机（①约访→②寒暄→③事实发现→④产服讲解→⑤异议处理→⑥成交）+ 4 模式（A1 考试 / A2 对练 / B 顾问扮演 / C 实时推荐）
- **话术推荐**：`ai-coach-script-recommend` 按阶段输出稳健/进攻/共情 3 套话术与客户可能反应（纯生成器，由编排器调用）
- **高净值人群异议处理**：`ai-coach-hnw-objection` 基于 LSCPA 五步法应对可投资资产 1000 万以上客户 7 类异议，支持诊断/快速话术/陪练/点评/雷区 5 种模式
- **陪练点评**：`ai-coach-stage-evaluation` 7 模块 100 分制 + 异议难度系数加权 + S/A/B/C/D 等级评定，支持阶段点评与完整点评
- **对练产品入库**：`ai-coach-product-spec` 仅基于用户上传的本地文档生成产品 Wiki 与销售话术库，不联网、不编造
- 纯推理编排，全部 Skill 在 Agent 内调度

子 Skill 分工见下表。

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/intelligent-training-coach/`](../../../scenario/intelligent-training-coach/) |
| 典型流程 | 产品入库 → 陪练编排（对练/考试）→ 话术推荐 → 异议处理 → 阶段/综合点评 |
| 目标用户 | 保险/银行/券商/私行一线销售人员、财富顾问 |

## 子 Skill 清单

| 子目录 | 英文名称 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|----------|------|------------|
| `ai-coach-practice-master/` | `ai-coach-practice-master` | 智能陪练编排器技能 | 6 阶段状态机 + 4 模式编排，每轮调度下游技能生成话术/处理异议/输出点评；支持阶段回退（④→③、⑤→③、⑥→⑤）与隐性完成信号检测（≥2 条客观信号） | 是 |
| `ai-coach-script-recommend/` | `ai-coach-script-recommend` | 分阶段话术推荐技能 | 纯话术生成器，按 6 阶段输出稳健/进攻/共情 3 套话术 + 客户可能反应；性格维度 × 财富代际维度适配 | 否（由编排器调用） |
| `ai-coach-hnw-objection/` | `ai-coach-hnw-objection` | 高净值人群异议处理技能 | LSCPA 五步法应对 7 类异议（收益/信任/费用/决策延迟/传承/法税/隐私），5 种模式（诊断/快速话术/陪练/点评/雷区） | 是 |
| `ai-coach-stage-evaluation/` | `ai-coach-stage-evaluation` | 陪练点评技能 | 7 模块 100 分制（约访 5/寒暄 5/事实发现 15/方案讲解 15/价值塑造 10/异议 40/成交 10）+ LSCPA 异议难度系数加权 + S/A/B/C/D 等级 | 是 |
| `ai-coach-product-spec/` | `ai-coach-product-spec` | 对练产品入库技能 | 解析 PDF/Word/PPT/文本，按 7 模块模板生成产品 Wiki 与销售话术库；仅基于本地文档，不联网 | 是 |

每个子目录必须包含符合标准的 `SKILL.md`。

## 目录约定

```
intelligent-training-coach/
├── README.md                                  # 组合包必填
│
├── ai-coach-practice-master/                  # 陪练编排器
│   └── SKILL.md
│
├── ai-coach-script-recommend/                 # 话术推荐
│   ├── SKILL.md
│   └── references/
│       ├── customer-types.md
│       └── example.md
│
├── ai-coach-hnw-objection/                    # 高净值人群异议处理
│   ├── SKILL.md
│   └── references/
│       ├── hnw-profile.md
│       ├── objection-library.md
│       └── test-cases.md
│
├── ai-coach-stage-evaluation/                 # 陪练点评
│   ├── SKILL.md
│   ├── config.json
│   ├── templates/
│   │   └── evaluation.md
│   └── references/
│       └── test-cases.md
│
└── ai-coach-product-spec/                     #对练产品入库
    ├── SKILL.md
    ├── config.json
    ├── requirements.txt
    ├── product-index.md
    ├── scripts/
    │   └── extract_doc.py
    └── templates/
        ├── product_wiki.md
        └── script_template.md
```
