---
name: investment-reconciliation
description: |
  主机对账场景 Skill - 用于基金与资管计划投资申购的指令认领和份额确认处理。
  
  当用户提到以下场景时触发此 Skill：
  - 基金与资管计划投资申购对账
  - 主机指令认领处理
  - 投资组合指令匹配邮件附件
  - 申购确认份额确认操作
  - 需要从邮箱下载附件并处理 PDF
  - 需要匹配指令与邮件附件后进行认领确认
  
  【重要】工作流程（必须严格按顺序执行）：
  1. 【检查指令】Playwright 登录 http://localhost:8000/instructions，筛选待认领指令并统计数量
  2. 【下载附件】调用 email-client skill 获取 126邮箱 + Coremail邮箱 邮件，下载附件并合并去重
  3. 【解析附件】调用 pdf-parser skill 解析 PDF 附件获取数据（份额、手续费等）
  4. 读取指令信息并保存为 JSON
  5. 【匹配】step_match 匹配指令与邮件附件（投资组合+金额+日期）
  5.5【双通道比对】同时调用 data-comparison skill 做字段级比对（匹配阶段:金额一致）
  6. 【有匹配且比对通过才继续】认领指令，确认份额，填写手续费
  7. 填写待提交状态的补充信息（备注等）
  8. 上传附件
  9. 【提交前再次 data-comparison 校验金额+份额+手续费】通过后提交指令
  【重要】只有 step_match 匹配 且 data-comparison 比对通过 的指令才能继续认领和提交，没有匹配附件或比对不通过的指令需要标记并通知用户
  【重要】所有写操作（认领/填字段/上传附件/提交）均通过 Playwright 浏览器 UI 操作完成，不通过 API 调用执行：
  - 认领：UI 点击认领按钮
  - 填字段+备注：UI 打开"补充信息"弹窗，填写确认份额/手续费/备注等字段
  - 上传附件：UI 打开"查看详情"弹窗，通过文件选择控件上传
  - 提交：UI 点击提交按钮
  - 数据读取：UI 打开"查看详情"弹窗或从表格行文本解析，不通过 fetch /api
---

# Investment Reconciliation Skill

主机对账场景 - 基金与资管计划投资申购指令认领与份额确认。

## 工作流程总览

```
┌─────────────────────────────────────────────────────────────────────┐
│                    主机对账处理流程                                    │
├─────────────────────────────────────────────────────────────────────┤
│  1. 【检查指令】登录系统，筛选待认领指令并统计数量                     │
│  2. 【下载附件】126邮箱 + Coremail邮箱 同时下载附件，合并去重           │
│  3. 【解析附件】pdf-parser → 解析 PDF 数据（份额、手续费）             │
│  4. 读取指令信息 → 保存 JSON                                          │
│  5. 【匹配】step_match：投资组合+确认金额+日期 匹配附件                │
│  5.5【双通道比对】调用 data-comparison 做字段级比对                    │
│      (匹配阶段:金额一致;提交前:金额+份额+手续费全部一致)               │
│  6. 【有匹配且比对通过才继续】认领指令 → 确认份额 → 填写手续费          │
│  7. 填写待提交状态信息（备注等）                                       │
│  8. 上传附件                                                         │
│  9. 【提交前再次 data-comparison 校验】通过后提交指令                  │
├─────────────────────────────────────────────────────────────────────┤
│  ⚠️ 没有匹配附件 或 data-comparison 比对不通过 → 标记并通知用户，       │
│     不进行认领/提交                                                   │
│  ⚠️ 无待认领指令时 → 直接结束，无需下载邮件附件                        │
└─────────────────────────────────────────────────────────────────────┘
```

## 【重要】执行前提

⚠️ **每次执行前必须先检查是否存在待认领指令**

### 第零步：检查待认领指令

**必须执行！** 在开始任何处理之前，先登录系统检查是否存在待认领指令。

### 执行步骤

1. 访问 http://localhost:8000/instructions
2. 登录（User-01 / __YOUR_PASSWORD__）
3. 设置筛选条件：
   - 业务类型：基金与资管计划投资申购
   - 资金方式：非出款
   - 业务阶段：申购确认
4. 点击查询，统计待认领指令数量

### 判断逻辑

```
IF 待认领指令数量 == 0 THEN
    输出"暂无待认领指令，无需处理"
    结束流程（无需下载邮件附件）
ELSE
    输出"发现 X 条待认领指令，开始处理"
    继续执行第1步及后续步骤
END
```

⚠️ **不要在未检查的情况下直接告诉用户"对账成功"或"已完成"**

## 前提条件

- Python 环境已安装 Playwright：`pip install playwright && playwright install chromium`
- email-client skill 已安装
- pdf-parser skill 已安装
- data-comparison skill 已安装
- 目标系统：http://localhost:8000/instructions
- 登录凭证：用户见 `skills/investment-reconciliation/config/.env` 的 `AAS_ACCOUNT`， 密码见 `skills/investment-reconciliation/config/.env` 的 `AAS_PASSWORD`（勿在文档写明文口令）

---

## 第一步：登录并筛选指令

使用 Playwright 自动化登录目标系统，筛选符合条件的指令。

### 筛选条件

| 字段 | 值 |
|------|-----|
| 用户 | User-01 |
| 业务类型 | 基金与资管计划投资申购 |
| 资金方式 | 非出款 |
| 业务阶段 | 申购确认（待认领） |

### 执行方式

读取并执行 `scripts/login_and_filter.py` 脚本，或使用 browser_agent 子代理。

### 输出

- 指令列表（JSON 格式）
- 字段：指令编号、业务类型、业务阶段、投资组合、投资名称、确认金额

---

## 第二步：获取邮件附件（同时查询两个邮箱）

【重要】需要同时查询 126 邮箱和 Coremail 邮箱，合并下载所有相关附件。

### 邮箱配置

| 邮箱类型 | 配置来源 | 配置文件路径 |
|----------|----------|--------------|
| 126邮箱 | email-client skill | `skills/email-client/config/.env` |
| Coremail | email-client skill | `skills/email-client/config/.env` |

### 邮箱配置示例（.env）

```env
# Webmail 演示邮箱登录
WEBMAIL_PASSWORD=__YOUR_PASSWORD__

# 126 邮箱
EMAIL_126_ACCOUNT=__YOUR_EMAIL__
EMAIL_126_PASSWORD=__YOUR_PASSWORD__
EMAIL_126_AUTH_CODE=__YOUR_PASSWORD__

# Coremail 公司邮箱
COREMAIL_ACCOUNT=__YOUR_EMAIL__
COREMAIL_PASSWORD=__YOUR_PASSWORD__
COREMAIL_BASE_URL=http://localhost:18082
```

### 输入参数

- 日期范围：当前日期或用户指定
- 关键字：基金申购、份额确认、资管计划、确认单 等

### 执行方式

**重要前提：只对「有效配置」的邮箱执行下载。**

有效配置判定（`is_valid_credential`）：
- 有效：值非空，且不是占位符（`__YOUR_EMAIL__` / `__YOUR_PASSWORD__` 等以 `__` 开头结尾的值）
- 无效：空值、None、或占位符

行为规则：
- **126 邮箱**：仅当 `EMAIL_126_ACCOUNT` 和 `EMAIL_126_AUTH_CODE` 均为有效配置时，才调用 126 客户端下载；否则默认跳过（不调用客户端）
- **Coremail**：仅当 `COREMAIL_ACCOUNT` 和 `COREMAIL_PASSWORD` 均为有效配置时，才调用 Coremail 客户端下载；否则默认跳过
- **下载失败重试**：有效配置下若下载失败（非 0 退出码、超时、或 stderr 含登录失败/401 等认证错误），自动稍后重试，最多 `EMAIL_MAX_RETRY`(3) 次、间隔 `EMAIL_RETRY_DELAY`(5) 秒
- **超时控制**：邮箱客户端单次调用超时 `EMAIL_TIMEOUT`(60) 秒（登录+列表+下载附件；模拟服务单请求约 2s，4 封邮件约 16s，需留足余量）；重试期间仍超时则跳过该邮箱
- 没有任何邮箱有效配置时，跳过邮件下载步骤

下载编排由 `scripts/reconciliation.py` 的 `step_download_emails()` 统一实现：按上述规则校验配置有效性，仅对有效邮箱调用对应客户端（126 → `mail126_imap.py`，Coremail → `coremail_email.py`），并处理失败重试与超时跳过。

### 命令行执行

```bash
# 126 邮箱
python skills/email-client/scripts/mail126_imap.py \
  -a "__YOUR_EMAIL__" -p "__YOUR_PASSWORD__" \
  --date "2026-07-21" --keyword "基金 申购 确认" \
  --output-dir "./output/emails/126"

# Coremail 邮箱
python skills/email-client/scripts/coremail_email.py \
  -a "__YOUR_EMAIL__" -p "__YOUR_PASSWORD__" \
  --base-url "http://localhost:18081" \
  --date "2026-07-21" --keyword "基金 申购 确认" \
  --output-dir "./output/emails/coremail"
```

### 邮件列表合并与去重

本技能支持从多个邮箱来源（如 126 邮箱、Coremail）拉取邮件及附件，按「发件人 + 主题 + 日期」对邮件去重，并标注来源（126 / coremail），输出合并后的统一邮件列表（`merged_emails.json`）。

### 附件合并与去重

附件按「文件名 + 大小」去重，同一附件只保留一份（仅 `.pdf` / `.zip`），输出合并后的附件统一列表。合并去重逻辑由 `scripts/reconciliation.py` 的 `step_download_emails()` 在下载完成后统一执行，无需手动处理。

### 输出

- 126邮箱邮件列表 + 附件路径
- Coremail邮件列表 + 附件路径
- **合并后的邮件列表**（按发件人+主题+日期去重）
- **合并后的附件列表**（按文件名+大小去重）
- 输出目录结构：
```
output/emails/
├── 126/          # 126邮箱下载结果（仅有效配置时生成）
│   └── 2026-07-21/
│       ├── emails_2026-07-21.json
│       └── attachments/
│           └── {email_id}/
│               └── {附件文件}
├── coremail/     # Coremail邮箱下载结果（仅有效配置时生成）
│   └── 2026-07-21/
│       ├── emails_2026-07-21.json
│       └── attachments/
│           └── {email_id}/
│               └── {附件文件}
└── merged/       # 【合并去重后的结果】
    └── merged_emails.json       # 合并去重后的邮件列表（附件不复制，仍保留在各自邮箱目录）
```

---

## 第三步：解析 PDF 附件

调用 pdf-parser skill 解析下载的 PDF 文件。

### 执行方式

```
使用 pdf-parser skill，对每个 PDF 文件：
- 提取文本内容
- AI 识别关键字段：份额、手续费、投资金额、产品名称等
```

### 输出

- PDF 解析结果（结构化数据）
- 字段：产品名称、份额、手续费、投资金额、确认日期等

---

## 第四步：读取并保存指令信息

将筛选出的所有指令信息整理为 JSON 文件。

### 输出格式

```json
{
  "instructions": [
    {
      "instruction_id": "指令编号",
      "business_type": "业务类型",
      "business_stage": "业务阶段",
      "management_name": "投资组合",
      "product_name": "投资名称",
      "subscription_amount": "确认金额"
    }
  ],
  "total_count": 10,
  "export_time": "2026-07-25T17:51:02+08:00"
}
```

### 保存位置

```
skills/investment-reconciliation/output/instructions.json
```

---

## 第五步：匹配指令与邮件附件（双通道）

根据指令信息和附件内容进行智能匹配，**同时**用 data-comparison 做字段级比对（双通道）。

### 通道 1：step_match 匹配规则

| 匹配维度 | 优先级 | 说明 |
|----------|--------|------|
| 投资组合 + 产品名称 | 高 | 投资组合名称和产品名称完全匹配 |
| 确认金额 | 中 | 金额误差在1%以内 |
| 日期范围 | 低 | 邮件日期与指令日期相近 |

### 通道 2：data-comparison 字段级比对

主控脚本在 step_match 后调用 `step_data_comparison()`（`scripts/reconciliation.py`）：
- 通过 `sys.path` 导入 `data-comparison` 技能的 `DataComparator`（`skills/data-comparison/data_comparison.py`）
- **step_match 负责确定配对关系，data-comparison 对已配对的 (指令, PDF) 逐对调用 `compare_instructions_with_ai()` 做字段级校验**（避免同产品名多笔时取第一条错配）
- 匹配阶段使用 `config/data_comparison_match.yaml`（只强校验**确认金额**，份额/手续费待填不拦截）
- 返回通过名单（status == "matched" 的指令号集合）

```python
# reconciliation.py 中的双通道判定
matched, unmatched = step_match(instructions, pdfs)                      # 通道1
dc_passed, dc_report = step_data_comparison(instructions, pdfs, matched,
                                            match_config=DC_MATCH_CONFIG) # 通道2
# 只有 step_match 命中 且 data-comparison 金额一致 的指令才进入处理
matched = [m for m in matched if m.instruction.instruction_id in dc_passed]
unmatched.extend([m.instruction for m in dc_failed])                     # 比对失败并入待人工
```

### 【关键判断】匹配结果处理

```python
# 匹配结果判断逻辑(双通道)
if matches and dc_passed:
    print(f"✅ 双通道通过：{len(matches)} 条指令")
    print("开始执行认领和提交流程...")
    # 继续执行第六步及后续步骤
else:
    print("⚠️ 警告：无指令通过双通道比对")
    print("未匹配/比对失败指令列表：", unmatched_instructions)
    print("请检查邮件日期范围、关键字或字段差异")
    # 标记未匹配的指令，通知用户
    # 【重要】不进行认领操作，等待用户确认
```

### 【重要】只有双通道通过才能认领

⚠️ **严格遵守以下规则：**

```
IF 指令有匹配的邮件附件 AND data-comparison 金额比对通过 THEN
    执行第六步：认领指令
    执行第七步：填写待提交状态信息
    执行第八步：上传附件
    执行第九步：提交指令（提交前还会再次 data-comparison 校验）
ELSE
    标记该指令为"待人工处理"
    通知用户：该指令未匹配到相关附件或比对不通过，需要人工确认
    跳过第六步至第九步
END
```

### 输出格式

```json
{
  "matches": [
    {
      "instruction_id": "指令编号",
      "email_id": "邮件ID",
      "attachment_path": "附件路径",
      "pdf_data": { /* PDF 解析结果 */ },
      "match_confidence": 0.95,
      "match_reason": "投资组合名称匹配 + 确认金额一致"
    }
  ],
  "unmatched_instructions": [
    {
      "instruction_id": "指令编号",
      "reason": "未找到匹配的邮件附件",
      "instruction_info": { /* 指令详情 */ }
    }
  ],
  "unmatched_emails": ["邮件ID列表"],
  "summary": {
    "total_instructions": 5,
    "matched_count": 3,
    "unmatched_count": 2,
    "match_rate": "60%"
  }
}
```

### 通知用户模板

当存在未匹配指令时，必须通知用户：

```
⚠️ 以下指令未匹配到相关邮件附件，无法自动处理：

| 指令编号 | 投资组合 | 确认金额 | 原因 |
|----------|----------|----------|------|
| INS20260725002 | 示例家族·0000号财富服务 | 20.00万 | 未找到匹配附件 |

请确认：
1. 邮件日期范围是否正确
2. 附件是否已正确下载
3. 是否需要手动处理这些指令
```

---

## 第六步：认领指令并确认份额

⚠️ **【重要】只有匹配到附件的指令才能执行此步骤**

### 前置条件检查

```python
# 只有匹配表中存在的指令才能认领
for instruction in instructions:
    if instruction["instruction_id"] in matched_instruction_ids:
        # 执行认领操作
        execute_claim(instruction)
    else:
        # 跳过，标记为待人工处理
        mark_as_pending_manual(instruction)
```

### 操作步骤（仅对有匹配的指令执行）

1. **认领指令**：在系统中将指令状态改为"已认领"
2. **确认份额**：根据匹配的 PDF 附件信息填写确认份额
3. **填写手续费**：如果手续费为空，从匹配的 PDF 中提取并填写

### 手续费处理规则

```
IF 手续费为空 OR 手续费 == "" THEN
    从匹配的 PDF 中提取手续费数据
    填写到表单
ELSE
    保留原手续费值
END
```

### 输出

- 认领成功列表：`[已认领的指令ID列表]`
- 认领失败列表：`[失败指令ID及原因]`
- 跳过的指令：`[无匹配附件的指令ID列表]`

---

## 第七步：填写待提交状态信息

⚠️ **【重要】只有匹配到附件且已认领的指令才能执行此步骤**

### 操作步骤（仅对已认领的指令执行）

1. 等待指令状态变为"待提交"
2. 查看表单中的必填字段
3. 填写备注等补充信息
4. 确保所有必填字段已填写

### 待填写信息

| 字段 | 说明 | 来源 |
|------|------|------|
| 备注 | 补充说明 | 填写"系统自动处理"或匹配附件信息 |
| 其他必填字段 | 根据系统要求 | 查看表单实际字段 |

---

## 第八步：上传附件

⚠️ **【重要】只有匹配到附件的指令才能执行此步骤**

### 操作步骤（仅对有匹配的指令执行）

1. 在指令详情页找到"上传附件"按钮或区域
2. 点击上传按钮
3. 选择对应的 PDF 附件文件（来自第五步匹配结果）
4. 等待上传完成
5. 确认附件已成功上传

### 附件来源

- 来自第五步匹配结果中的 `attachment_path`
- 来自第二步下载的邮件附件

---

## 第九步：提交指令

⚠️ **【重要】只有完成上述所有步骤且通过提交前 data-comparison 校验的指令才能执行提交**

### 前置条件

提交前必须确认以下条件都已满足：
1. ✅ 指令已认领（第六步）
2. ✅ 待提交状态信息已填写（第七步）
3. ✅ 附件已上传（第八步）
4. ✅ **提交前 data-comparison 完整校验通过**（金额 + 份额 + 手续费全部一致）

```python
# 提交前检查(主控脚本 step_process_instruction 5d2 步骤)
# 用服务端最新数据(confirm_amount/confirm_shares/commission_fee)与 PDF 比对:
#   _verify_before_submit(aas, instr, pdf) -> DataComparator.compare_instructions_with_ai()
#   全部字段一致才允许点击提交,否则返回失败并标记差异
ok_verify, diff_summary = _verify_before_submit(aas, instr, pdf)
if not ok_verify:
    result.error = f"提交前 data-comparison 比对不通过: {diff_summary}"
    return result   # 不提交,等待人工复核
```

### 操作步骤

1. 确认所有必填字段已填写
2. 确认附件已上传
3. **再次运行 data-comparison 比对确认金额/份额/手续费一致**
4. 点击"提交"按钮
5. 等待提交成功确认

### 提交后状态

提交成功后，指令状态应变为"已提交"或"待审核"。

### 输出

- 提交成功列表：`[已提交的指令ID列表]`
- 提交失败列表：`[失败指令ID及原因]`（含 data-comparison 比对不通过）
- 最终处理报告（含双通道比对小节）

---

## 关键字段映射

| 系统字段 | JSON 字段 | 说明 |
|----------|-----------|------|
| 投资组合 | management_name | 组合名称 |
| 投资名称 | product_name | 产品/基金名称 |
| 确认金额 | subscription_amount | 确认的申购金额 |

---

## 子代理说明

### browser_agent

用于执行 Playwright 自动化操作：
- 登录系统
- 筛选指令
- 认领指令
- 填写表单

### email_client skill

用于：
- 连接邮箱服务器
- 搜索邮件
- 下载附件

### pdf_parser skill

用于：
- 解析 PDF 文件
- AI 提取关键信息

---

## 错误处理

| 错误类型 | 处理方式 |
|----------|----------|
| 登录失败 | 重试 3 次，间隔 5 秒 |
| 无匹配指令 | 输出警告，继续处理附件 |
| 附件解析失败 | 跳过该附件，记录日志 |
| 认领失败 | 重试，记录失败原因 |
| **邮箱凭据无效/占位符** | **跳过该邮箱下载（不调用客户端）** |
| **邮箱下载失败/超时** | **稍后重试，最多 3 次，间隔 5 秒（EMAIL_MAX_RETRY=3, EMAIL_RETRY_DELAY=5）** |
| **邮箱操作超时** | **10秒超时自动跳过，继续执行后续步骤** |
| **浏览器操作超时** | **30秒超时自动跳过，记录错误** |

### 超时控制机制

为提高脚本健壮性，系统实现了超时跳过机制：

```python
# 邮箱操作超时：10秒
EMAIL_TIMEOUT = 10  # 秒

# 单个操作超时：30秒
OPERATION_TIMEOUT = 30  # 秒
```

当邮箱等耗时操作超过设定时间未响应时：
1. 记录警告日志：`[WARN] xxx邮箱获取超时(10秒)，跳过继续执行`
2. 返回空结果
3. 继续执行后续步骤，不阻塞整个流程

### 日志级别

支持分级别日志输出：

| 级别 | 说明 | 使用场景 |
|------|------|----------|
| DEBUG | 详细调试信息 | 开发调试 |
| INFO | 一般信息 | 正常执行流程 |
| WARNING | 警告信息 | 超时、跳过等 |
| ERROR | 错误信息 | 失败、异常 |

命令行参数：`--log-level DEBUG|INFO|WARNING|ERROR`

### 日志输出示例

```
2026-07-25 21:16:16.123 [INFO]  ============================================================
2026-07-25 21:16:16.124 [INFO]    主机对账自动化任务开始
2026-07-25 21:16:16.125 [INFO]  ============================================================
2026-07-25 21:16:16.126 [INFO]  执行日期: 2026-07-25
2026-07-25 21:16:16.127 [INFO]  邮箱超时: 10秒
2026-07-25 21:16:16.128 [INFO]  操作超时: 30秒
2026-07-25 21:16:16.200 [INFO]  [步骤 1/9] 登录系统 - 进行中
2026-07-25 21:16:18.500 [INFO]  [步骤 1/9] 登录系统 - 成功
2026-07-25 21:16:18.600 [WARN]  126邮箱获取超时(10秒)，跳过继续执行
2026-07-25 21:16:18.700 [INFO]  匹配完成: 3/5 条指令匹配成功
```

---

## 使用示例

### 完整执行（推荐方式）

**推荐使用统一脚本执行**，一次启动浏览器会话完成所有操作：

```bash
# 处理指定日期的对账任务
python scripts/run_reconciliation.py --date 2026-07-21

# 仅下载和解析，不启动浏览器（调试用）
python scripts/run_reconciliation.py --date 2026-07-21 --no-browser

# 处理今天
python scripts/run_reconciliation.py
```

### 优势对比

| 方式 | 浏览器启动次数 | 执行时间 | 适用场景 |
|------|--------------|---------|---------|
| 统一脚本 | **1次** | 约2-3分钟 | **日常批量处理（推荐）** |
| 多步task_tool | 3-5次 | 约10分钟+ | 仅调试用 |

### 统一脚本特性

- ✅ **单次启动**：浏览器只启动一次，复用同一会话处理所有指令
- ✅ **并行下载**：126邮箱和Coremail同时下载
- ✅ **智能匹配**：自动匹配指令与PDF附件
- ✅ **批量处理**：在同一次浏览器会话中处理所有匹配的指令
- ✅ **日志记录**：完整执行日志便于排查

### 旧方式（task_tool多步调用）

仅供调试参考，生产环境不推荐：
1. task_tool browser_agent → 检查指令
2. task_tool email-client → 下载附件
3. task_tool pdf-parser → 解析PDF
4. task_tool browser_agent → 认领并提交（可能多次超时）

### 指定日期范围

用户说："帮我处理 2026-07-20 到 2026-07-25 的对账"

系统将按指定日期范围执行。

---

## 参考文件

- `scripts/run_reconciliation.py` - **统一执行脚本（推荐）** - 一次启动浏览器完成所有操作
- `scripts/reconciliation.py` - **主控脚本 v2（当前实际使用）** - 含 step_match + data-comparison 双通道比对
- `scripts/login_and_filter.py` - Playwright 登录筛选脚本
- `scripts/claim_instruction.py` - 指令认领脚本(原始版本,部分逻辑已过时)
- `agents/browser_tasks.md` - 浏览器任务指引
- `config/data_comparison_match.yaml` - **data-comparison 匹配阶段金额专用配置**

## data-comparison 集成说明

主控脚本 `reconciliation.py` 集成了 `data-comparison` skill（`skills/data-comparison/data_comparison.py`），形成**双通道比对**：

| 阶段 | 通道1（step_match） | 通道2（data-comparison） | 判定 |
|------|--------------------|--------------------------|------|
| 匹配阶段 | 投资组合+金额+日期匹配附件 | `compare_instructions_with_ai()` 金额字段一致（用 `data_comparison_match.yaml`） | 两侧都通过才认领 |
| 提交前 | 已认领/已填字段/已上传附件 | `_verify_before_submit()` 金额+份额+手续费全部一致 | 全部一致才提交 |

依赖：`data-comparison` 技能目录可导入（`sys.path` 方式），`pandas`/`yaml` 缺失时降级为基础 JSON 解析。

## 性能优化说明

### 问题分析

传统多步执行方式存在以下性能问题：
1. **多次启动浏览器**：每次 task_tool 调用都重新启动 Playwright，约30-60秒/次
2. **串行依赖**：每步必须等前一步完成
3. **超时重试**：复杂操作容易超时导致重新执行

### 优化方案

统一脚本 `run_reconciliation.py` 通过以下方式提升性能：

| 优化项 | 优化前 | 优化后 |
|--------|--------|--------|
| 浏览器启动 | 3-5次 | **1次** |
| 邮件下载 | 串行 | **并行** |
| 附件处理 | 每条单独处理 | **批量处理** |
| 执行时间 | 10分钟+ | **2-3分钟** |

### 浏览器会话复用原理

```
┌─────────────────────────────────────────────────────────────┐
│  传统方式（多次启动）                                        │
├─────────────────────────────────────────────────────────────┤
│  task_tool #1 → 启动浏览器 → 检查指令 → 关闭浏览器          │
│  task_tool #2 → 启动浏览器 → 下载邮件 → 关闭浏览器          │
│  task_tool #3 → 启动浏览器 → 认领 → 超时！                  │
│  task_tool #4 → 启动浏览器 → 重试认领 → 关闭浏览器          │
└─────────────────────────────────────────────────────────────┘

┌─────────────────────────────────────────────────────────────┐
│  优化方式（单次会话）                                        │
├─────────────────────────────────────────────────────────────┤
│  run_reconciliation.py                                     │
│  ├── 启动浏览器（1次）                                       │
│  ├── 登录 + 检查指令                                        │
│  ├── 并行下载邮件（126 + Coremail）                          │
│  ├── 解析PDF                                                │
│  ├── 匹配指令与附件                                          │
│  ├── 循环处理每条指令（复用同一会话）                        │
│  │   ├── 认领 → 填字段 → 确认                               │
│  │   ├── 上传附件                                           │
│  │   └── 提交                                               │
│  └── 关闭浏览器                                             │
└─────────────────────────────────────────────────────────────┘
```

---

## 内部实现细节与经验沉淀说明

以下内容已迁移至内部知识库，不在公开版本中维护：

- 实际 UI 操作细节（DOM 选择器、行按钮结构、弹窗/dialog 处理方式）
- 已知陷阱清单与按钮语义定位经验
- 团队复盘与历史故障教训（含内部事件记录与 API 契约核验结论）

公开版本仅保留业务语义层面的工作流步骤与输入输出约定。写操作（认领/回填/上传/提交）由主控脚本默认以 dry-run 只读模式运行，显式传入 `--execute` 开关并经人工确认后才执行，仅在受控环境执行；生产使用需走内部审批流程。


