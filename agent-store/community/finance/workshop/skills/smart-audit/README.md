# smart-audit — 智能审核技能组合包

> 本文件是 **Skill 组合包（含多个子 Skill）** 根目录的标准 README。  
> - 组合包根目录：本 `README.md`（必填）；英文名称填 `smart-audit`（与根目录名一致）  
> - 每个子 Skill：各自目录下的 `SKILL.md`（必填）；英文名称填子目录名  
> - 原子 Skill（无子目录）：只需根目录 `SKILL.md`，可不设本 README  

| 中文名称 | 智能审核技能组合包 |
| ---- | ------------------ |
| 英文名称 | smart-audit |

覆盖银行凭证智能审核两大工作流：**限额解控凭证审核**（图像分类 → 合规 / 完整性 / 相关性多维度审核）与**凭证要素结构化提取**（分类 → 质量评估 → 字段定位 → 要素提取），并为新审核节点 / 新凭证类型提供提示词冷启动能力。

## 基本功能

- 限额解控凭证图像分类（身份类 / 来源类 / 关系证明 / 审查表 4 大类及子类型）
- 合规性、完整性、相关性多维度并行审核，输出结构化审核结论
- 通用凭证分类（发票 / 收据 / 银行单据等预定义类型）与图像质量、元素等级评估
- 字段边界框定位与多凭证类型要素结构化提取（含信用证专用提取）
- 审核提示词与提取提示词的冷启动生成与迭代优化
- 子 Skill 分工见下表

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/smart-audit/`](../../../scenario/smart-audit/) |
| 典型流程（限额解控审核） | 上传凭证图片 → `audit-limit-release-img-classify` 图像分类 →（并行）`audit-limit-release-compliance-analyze` / `audit-limit-release-integrity-analyze` / `audit-limit-release-relevance-analyze` → 汇总审核结论 |
| 典型流程（凭证要素提取） | 凭证图片 → `extractor-img-classify` 分类 → `extractor-img-feature-judge` 质量评估 → `extractor-img-bbox-locate` 字段定位 → `extractor-general-factor-extract`（路由到 `extractor-credit-letter-factor-extract`）→ 输出结构化字段 |
| 典型流程（冷启动） | `audit-prompt-cold-start` / `extractor-prompt-cold-start` 为新审核节点 / 新凭证类型生成提示词 |
| 目标用户 | 银行限额解控审核岗、凭证要素录入岗、合规审核员 |

## 子 Skill 清单

本组合包含 11 个子 Skill，分属「限额解控审核」与「凭证要素提取」两条工作流。

### 限额解控审核（audit-limit-release-*）

| 子目录 | 英文名称 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|----------|------|------------|
| [`audit-limit-release-img-classify/`](audit-limit-release-img-classify/) | audit-limit-release-img-classify | 凭证图像分类技能 | 将凭证图片分类为身份类 / 来源类 / 关系证明 / 审查表 4 大类及子类型 | 是 |
| [`audit-limit-release-compliance-analyze/`](audit-limit-release-compliance-analyze/) | audit-limit-release-compliance-analyze | 合规性审核技能 | 对已分类图片逐图判断合规性（通过 / 不通过 / 待人工审核） | 是 |
| [`audit-limit-release-integrity-analyze/`](audit-limit-release-integrity-analyze/) | audit-limit-release-integrity-analyze | 完整性审核技能 | 判断关系证明 / 身份类 / 来源类材料是否齐全（通过 / 部分通过 / 不通过 / 待人工判断） | 是 |
| [`audit-limit-release-relevance-analyze/`](audit-limit-release-relevance-analyze/) | audit-limit-release-relevance-analyze | 相关性审核技能 | 判断凭证与可疑交易的相关性（强相关 / 弱相关 / 不相关 / 待人工判断） | 是 |
| [`audit-prompt-cold-start/`](audit-prompt-cold-start/) | audit-prompt-cold-start | 审核提示词冷启动生成技能 | 根据规则文档生成 7 段式审核提示词并支持迭代优化 | 是 |

### 凭证要素提取（extractor-*）

| 子目录 | 英文名称 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|----------|------|------------|
| [`extractor-img-classify/`](extractor-img-classify/) | extractor-img-classify | 凭证分类技能 | 将凭证图片分类到预定义类型（发票 / 收据 / 银行单据 / 合同等） | 是 |
| [`extractor-img-feature-judge/`](extractor-img-feature-judge/) | extractor-img-feature-judge | 图像特征维度分析与元素等级判断技能 | 6 维图像质量评估 + 15 种元素类型检测 + L1-L4 等级判断 | 是 |
| [`extractor-img-bbox-locate/`](extractor-img-bbox-locate/) | extractor-img-bbox-locate | 图像字段边界框定位技能 | 定位指定字段区域，输出千分制绝对坐标 bbox | 是 |
| [`extractor-general-factor-extract/`](extractor-general-factor-extract/) | extractor-general-factor-extract | 凭证要素结构化提取框架技能 | 多凭证类型统一提取入口，自动路由到专用子技能或配置 Prompt | 是 |
| [`extractor-credit-letter-factor-extract/`](extractor-credit-letter-factor-extract/) | extractor-credit-letter-factor-extract | 信用证要素结构化提取技能 | 两阶段流水线（VL 转 HTML + 8 LLM 并行）提取信用证 50+ 字段 | 是 |
| [`extractor-prompt-cold-start/`](extractor-prompt-cold-start/) | extractor-prompt-cold-start | 凭证要素提取提示词生成技能 | 根据凭证图片样例生成结构化提取提示词 | 是 |

每个子目录必须包含符合标准的 [`SKILL.md`](./audit-limit-release-img-classify/SKILL.md)。

## 目录约定

```
smart-audit/
├── README.md                                    # 组合包必填
├── audit-limit-release-img-classify/           # 限额解控·图像分类
│   ├── SKILL.md
│   └── scripts/ references/
├── audit-limit-release-compliance-analyze/     # 限额解控·合规性审核
│   └── SKILL.md
├── audit-limit-release-integrity-analyze/      # 限额解控·完整性审核
│   └── SKILL.md
├── audit-limit-release-relevance-analyze/       # 限额解控·相关性审核
│   └── SKILL.md
├── audit-prompt-cold-start/                    # 审核提示词冷启动
│   └── SKILL.md
├── extractor-img-classify/                     # 凭证分类
│   └── SKILL.md
├── extractor-img-feature-judge/                # 图像特征与元素等级
│   └── SKILL.md
├── extractor-img-bbox-locate/                  # 字段边界框定位
│   └── SKILL.md
├── extractor-general-factor-extract/           # 凭证要素提取框架
│   └── SKILL.md
├── extractor-credit-letter-factor-extract/    # 信用证要素提取
│   └── SKILL.md
└── extractor-prompt-cold-start/               # 提取提示词冷启动
    └── SKILL.md
```

新建组合包时可复制 `_skill_template/`，将 `_sub_skill_example/` 复制为真实子 Skill 目录。

## 合规与免责

- 合规 / 风控类 Skill 的审核与提取结论仅供参考，不构成最终监管报送、法律意见或合规决策依据，结果须经合格人员复核。
- C2 级个人金融信息（身份证号、银行卡号等）在推导与输出中需按 JR/T 0171-2020 要求掩码。
- 由 VL 视觉语言模型 / 文本 LLM 自动生成的内容可能存在偏差，关键业务须人工验证。
