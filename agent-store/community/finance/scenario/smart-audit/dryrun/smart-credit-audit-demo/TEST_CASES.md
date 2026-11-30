# 测试用例矩阵（TEST_CASES）

本目录 `data/credit-approval/` 下新增 10 组测试用例（`CR2601290001.json` ~ `CR2601290010.json`），用于验证信贷审核系统全流程能力。每条用例都是一个完整的 `CreditApprovalData`（申请概要 + 规则判定 + 材料审核），可直接被信贷审批页读取渲染。

> 用例中的姓名、身份证号、银行卡号、金额均为**构造的演示数据**（尾号呈 `0123/0234/0345` 测试序列），非真实个人数据。

---

## 一、快速运行

```bash
npm run dev
```

浏览器逐条访问（编号须匹配 `/^CR\d{10}$/`）：

| 用例 | 访问地址 |
|---|---|
| TC01 | http://localhost:3000/credit-approval/CR2601290001 |
| TC02 | http://localhost:3000/credit-approval/CR2601290002 |
| ... | ... |
| TC10 | http://localhost:3000/credit-approval/CR2601290010 |

页面会：
1. `useTokenPreloader` 取 IAM Token
2. 并行启动 4 路 AI 流式审核（mock 模式 `NEXT_PUBLIC_USE_MOCK_WORKFLOW=true` 离线可用；真实模式需云平台网络可达）
3. 流式完成后隐藏 AI 模块，读取本 JSON 的 `ruleJudgment` + `materialReview` 渲染规则判定区
4. 底部 ActionBar 根据 `exceptionRules` 弹出对应决策路径

> 若审批页 AI 卡片一直转，把 `.env.local` 设 `NEXT_PUBLIC_USE_MOCK_WORKFLOW=true` 走 mock 流，不影响用例数据展示。

---

## 二、用例矩阵（覆盖全能力）

| 用例 | 编号 | 申请人 | 关键特征 | 覆盖功能点 | 异常审核点 | 预期决策路径 |
|---|---|---|---|---|---|---|
| **TC01** 标准优质客户全通过 | CR2601290001 | 客户丙 | 个人信用贷 30万/36期，材料齐全一致 | 4 路 AI 无异常 + 材料全通过 | 无 | 直接「通过」(approved) |
| **TC02** 收入造假-拒绝 | CR2601290002 | 客户己 | 收入证明/流水/个税三方不符 | 收入交叉验证异常 + AI 生成拒绝原因 | 收入水平交叉验证×2 | 「拒绝」→ AI 拒绝原因 (rejected) |
| **TC03** 偿债比超标-风险覆盖 | CR2601290003 | 客户庚 | 50万/36期，偿债比 68.8%+存量房贷 | 偿债能力异常 + 风险覆盖对话框 | 个人偿债能力×1 | 「风险覆盖」强制填理由→人工覆盖 (adjusted) |
| **TC04** 身份信息不一致-拒绝 | CR2601290004 | 客户壬 | 身份证姓名与户口本姓名不一致（示例：A≠B） | 主体资格核实异常 + 材料审核 1 异常 | 借款人主体资格×2 | 「拒绝」(rejected) |
| **TC05** 房产已抵押-风险覆盖 | CR2601290005 | 客户癸 | 拟抵押房产已存量抵押 180万 | 资产负债异常 + 官方查询与声明不符 | 资产与负债×1 | 「风险覆盖」(adjusted) |
| **TC06** 企业信贷大额-通过 | CR2601290006 | 示例科技 | 企业信贷 80万/24期，财报流水一致 | 企业材料类型 + 4 路 AI 通过 + 大额审批 | 无 | 「通过」(approved) |
| **TC07** 征信不良+多头借贷-拒绝 | CR2601290007 | 客户子 | 3 次逾期+5 家未结清+8 次硬查询 | 征信异常 + 偿债比异常 + 收入异常（多重异常） | 信用历史/偿债能力/收入交叉×3 | 「拒绝」(rejected) |
| **TC08** 高龄退休+共借-通过关注 | CR2601290008 | 客户丑 | 65 岁退休金 4,200 元，子女共借 | 年龄边界 + 偿债比关注显示 + 共同还款承诺书 | 无（含「通过但需关注」提示） | 「通过」(approved) |
| **TC09** 材料待补件-退回 | CR2601290009 | RTY | 流水 OCR 低分(68.2%)+个税缺失 | 材料审核 6/8 通过 + 待补件流转 + OCR 质量检测 | 无（材料层异常） | 退回补件（不进审批） |
| **TC10** 双异常-风险覆盖降额 | CR2601290010 | QWE | 收入不符+存量抵押+偿债比 151% | 收入异常+资产负债异常+偿债异常（多审核点叠加） | 收入/资产负债/偿债×3 | 「风险覆盖」→降额调整 (adjusted) |

---

## 三、能力覆盖清单（每项至少 1 条用例命中）

### 3.1 决策三态
- **直接通过**：TC01、TC06、TC08（`exceptionRules` 为空）
- **拒绝 + AI 生成拒绝原因**：TC02、TC04、TC07（触发 `/api/credit-approval/[id]/generate-rejection-reason`）
- **风险覆盖（人工覆盖 AI 判定）**：TC03、TC05、TC10（强制填 `overrideReason`，入操作日志）

### 3.2 四路 AI 审核维度（异常来源全覆盖）
- **借款人主体资格核实**：TC04（姓名不一致）
- **收入水平交叉验证**：TC02、TC07、TC10
- **资产与负债状况核实**：TC05、TC10
- **个人偿债能力计算**：TC03、TC07、TC10
- **全维度通过**：TC01、TC06、TC08

### 3.3 业务类型
- 个人信用贷：TC01~TC05、TC07~TC10
- 企业信贷：TC06（营业执照/财务报表/法人身份证/对公流水）

### 3.4 材料审核能力
- 全通过：TC01、TC02、TC03、TC05、TC06、TC08、TC10
- 部分异常（待补件）：TC04（户口本不符）、TC09（流水 OCR 低分 + 个税缺失）
- 材料分类覆盖：基础身份类 / 还款能力类 / 信用历史类 / 业务申请类

### 3.5 边界值与提示态
- 年龄边界（高龄 65 岁 + 子女共借）：TC08
- 偿债比边界（40%~200%+ 跨度）：TC01/TC08(安全) → TC03(超警戒) → TC07/TC10(超能力)
- 「通过，但需关注比率水平」提示态：TC01、TC08（`exceptionRules` 为空但有提示文本）

### 3.6 异常数量分级
- 单异常：TC03、TC05
- 双异常：TC04
- 三重异常：TC07、TC10
- 严重 / 警告 severity 两种：TC03(警告)、TC10(严重+警告)、TC07(严重+警告)

---

## 四、与既有 demo 数据的关系

- 既有 demo：`CR0000000001.json`（客户甲，收入造假异常→拒绝）= 本组 TC02 的同型样例。
- 本组 10 条用例**扩展**了演示场景维度，不修改既有数据。
- 申请列表页（`lib/api/applications.ts` 的 `DEMO_APPLICATIONS`）仍用既有 10 行；若希望列表也能跳到新用例，可参照既有行格式追加 `applicationNumber: 'CR2601290001'` 等（非必须，审批页直接按编号访问即可）。

---

## 五、数据结构说明

每条用例严格符合 `types/credit-approval.ts` 的 `CreditApprovalData`：

```
applicationSummary  { applicationNumber, applicantName, applicantIdNumber,
                      applicationAmount, applicationTerm, loanPurpose, applicationDate }
ruleJudgment
  ├ summary         { ruleSource, enabledDate, configuredBy,
  │                   totalRules, passedRules, exceptionRules }
  ├ auditPoints[]   { audit_point, rules[]: {rule_id, rule_description,
  │                   conclusion, reason, reference[], legal_basis} }
  └ exceptionRules[] { rule_id, audit_point, severity, rule_description,
                       conclusion, reason, reference, legal_basis }
materialReview
  ├ reviewer, reviewCompletedTime, totalMaterials, passedMaterials
  └ categories[]   { category, totalCount, passedCount, reviewer,
                      materials[]: {category, materialName, status,
                                     reviewTime, reviewer, summary} }
```

---

## 六、推荐验证顺序

1. **TC01** — 确认基线：4 路 AI 流 + 规则判定 + 全通过 + 直接批准按钮可点。
2. **TC09** — 验证材料审核层：待补件材料、OCR 置信度展示。
3. **TC02** — 验证拒绝路径：点「拒绝」→ AI 生成拒绝原因 → 可编辑 → 确认。
4. **TC03** — 验证风险覆盖：弹覆盖对话框 → 不填理由应被拦截 → 填理由后「人工覆盖」入操作日志。
5. **TC06** — 验证企业信贷：营业执照/财报等企业材料类型渲染。
6. **TC07 / TC10** — 验证多重异常叠加展示与拒绝原因生成。
7. **TC08** — 验证「通过但需关注」提示态与高龄边界。
