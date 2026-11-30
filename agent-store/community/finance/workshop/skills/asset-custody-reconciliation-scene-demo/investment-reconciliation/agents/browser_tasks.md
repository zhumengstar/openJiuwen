# Browser Tasks Agent

浏览器自动化任务指引 - 用于主机对账场景的 Playwright 操作。

## 任务类型

### 1. 登录任务

**目标**: 登录主机对账系统

**URL**: `http://localhost:8000/instructions`

**凭证**:
- 用户名: `User-01`
- 密码: 从 `skills/email-client/config/.env` 的 `AAS_PASSWORD` 读取（勿在文档写明文口令）

**操作步骤**:
1. 访问登录页面
2. 填写用户名和密码
3. 点击登录按钮
4. 等待页面加载完成
5. 验证登录成功（URL 不包含 login）

**成功标准**: 登录后停留在系统页面，可以访问指令列表

---

### 2. 筛选指令任务

**目标**: 筛选出符合条件的待认领指令

**筛选条件**:
| 字段 | 值 |
|------|-----|
| 业务类型 | 基金与资管计划投资申购 |
| 资金方式 | 非出款 |
| 业务阶段 | 申购确认 |

**操作步骤**:
1. 等待指令列表页面加载
2. 找到业务类型下拉框，选择"基金与资管计划投资申购"
3. 找到资金方式下拉框，选择"非出款"
4. 找到业务阶段下拉框，选择"申购确认"
5. 点击查询按钮
6. 等待查询结果加载

**输出**: 筛选后的指令列表

---

### 3. 认领指令任务

**目标**: 认领指定指令并填写份额信息

**操作步骤**:
1. 在指令列表中找到目标指令
2. 点击指令行打开详情
3. 点击"认领"按钮
4. 根据 PDF 数据填写份额信息
5. 如果手续费为空，从 PDF 中提取手续费并填写
6. 点击"确认"按钮

**PDF 数据字段映射**:
| PDF 字段 | 表单字段 |
|----------|----------|
| 份额 / share_amount | 份额 |
| 确认金额 / confirm_amount | 确认金额 |
| 手续费 / fee | 手续费 |
| 产品名称 / product_name | 产品名称 |

**手续费处理规则**:
```
IF 表单中手续费为空 THEN
    从 PDF 数据中提取手续费
    填写到手续费字段
ELSE
    保留原值
END
```

---

### 4. 批量认领任务

**目标**: 批量处理多条指令

**输入**: 匹配结果 JSON 文件，包含：
- 待认领指令列表
- 对应的邮件附件路径
- PDF 解析结果

**操作步骤**:
1. 读取匹配结果文件
2. 遍历每条待处理指令
3. 对每条指令执行认领任务
4. 记录处理结果
5. 生成处理报告

**错误处理**:
- 单条指令失败不影响其他指令
- 记录失败原因并继续处理
- 最终输出包含成功/失败统计

---

## 页面元素定位

具体 DOM 选择器属于 UI 实现细节，统一以 `reconciliation.py`（AASClient）内的实现为准，不在本文档维护清单，避免文档与页面实现脱节。

---

## 执行示例

### 登录并筛选

```python
import os
from playwright.sync_api import sync_playwright

with sync_playwright() as p:
    browser = p.chromium.launch(headless=False)
    page = browser.new_page()
    
    # 登录
    password = os.environ.get("AAS_PASSWORD", "__YOUR_PASSWORD__")  # 实际值放 .env,勿写明文
    page.goto("http://localhost:8000/instructions")
    page.fill("input[name='username']", "User-01")
    page.fill("input[name='password']", password)
    page.click("button[type='submit']")
    page.wait_for_load_state("networkidle")
    
    # 筛选
    page.select_option("select[name='businessType']", "基金与资管计划投资申购")
    page.select_option("select[name='fundMethod']", "非出款")
    page.select_option("select[name='businessStage']", "申购确认")
    page.click("button:has-text('查询')")
    
    # 获取结果
    rows = page.query_selector_all("table tbody tr")
    print(f"找到 {len(rows)} 条指令")
```

### 认领与填写（只读演示 + 受控写操作说明）

只读演示（打开详情、截图核对）可直接执行，不产生任何写操作：

```python
# 只读演示:打开指令详情并截图
row.click()
page.wait_for_selector(".detail-modal")
page.screenshot(path="instruction_detail.png")
```

写操作（认领/填字段/上传/提交）通过 `reconciliation.py` 执行，**默认 dry-run 只读**（只做检查+匹配、不实际操作）；显式传 `--execute` 参数才执行完整写链路。仅可在本地演示环境(http://localhost:8000)使用，执行前必须人工确认，禁止指向生产域名：

```python
# ---- 以下为 UI 写操作示意(仅参考) ----
# 实际写操作由 reconciliation.py 完成(默认 dry-run 只读,--execute 才执行),
# 仅可在本地演示环境(http://localhost:8000)使用,执行前必须人工确认。
#
# page.click("button:has-text('认领')")
# page.fill("input[name='shareAmount']", "10000")
# page.fill("input[name='confirmAmount']", "1000000")
#
# # 填写手续费（如果为空）
# fee_input = page.query_selector("input[name='fee']")
# if not fee_input.input_value():
#     page.fill("input[name='fee']", "500")
#
# page.click("button:has-text('确认')")
```

---

## 注意事项

1. **等待策略**: 每个操作后等待 `wait_for_load_state("networkidle")`
2. **超时处理**: 使用合理的超时时间，默认 10 秒
3. **错误重试**: 失败操作最多重试 3 次
4. **页面状态**: 确保页面加载完成后再进行下一步操作
5. **数据验证**: 填写前检查字段是否存在
