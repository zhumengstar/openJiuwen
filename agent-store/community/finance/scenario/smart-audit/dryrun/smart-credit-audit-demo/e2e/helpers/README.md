# 信贷审批 E2E 测试辅助工具

本目录包含信贷审批系统 E2E 测试的公共辅助工具和测试数据。

## 文件说明

### `credit-approval-data.ts`
测试数据常量和配置。

**主要内容：**
- `CREDIT_APPROVAL_TEST_DATA` - 完整的测试数据集
- `ROUTES` - URL路径常量
- `SELECTORS` - 常用元素选择器
- `TIMEOUTS` - 等待时间配置

**使用示例：**
```typescript
import { CREDIT_APPROVAL_TEST_DATA, ROUTES } from '../helpers/credit-approval-data'

test('example', async ({ page }) => {
  await page.goto(ROUTES.creditApproval(CREDIT_APPROVAL_TEST_DATA.applicationNumber))
  expect(CREDIT_APPROVAL_TEST_DATA.passedRules).toBe(7)
})
```

### `credit-approval-actions.ts`
信贷审批页面 Page Object Model。

**主要类：**
- `CreditApprovalPage` - 页面对象类，封装所有页面交互

**使用示例：**
```typescript
import { CreditApprovalPage } from '../helpers/credit-approval-actions'

test('reject application', async ({ page }) => {
  const approvalPage = new CreditApprovalPage(page)
  await approvalPage.goto()
  await approvalPage.rejectWithReason('收入验证失败')
  await approvalPage.verifySuccessMessage()
})
```

## Page Object Model 设计

`CreditApprovalPage` 类提供以下功能模块：

### 1. 导航和页面验证
```typescript
await approvalPage.goto()                    // 导航到审批页面
await approvalPage.waitForPageLoad()         // 等待页面加载
await approvalPage.verifyBasicInfo()         // 验证基本信息
```

### 2. 规则判定验证
```typescript
await approvalPage.verifyRuleResults()       // 验证规则统计
await approvalPage.expandPassedRules()       // 展开通过规则
await approvalPage.expandExceptionRules()    // 展开例外规则
await approvalPage.verifyRuleList(['规则1', '规则2'])
```

### 3. 材料审核验证
```typescript
await approvalPage.verifyMaterialResults()   // 验证材料统计
```

### 4. 决策操作
```typescript
// 拒绝申请
await approvalPage.clickRejectButton()
await approvalPage.fillRejectionReason('拒绝原因')
await approvalPage.confirmDialog()

// 或使用快捷方法
await approvalPage.rejectWithReason('拒绝原因')

// 通过申请
await approvalPage.clickApproveButton()
await approvalPage.confirmDialog()

// 调整额度
await approvalPage.adjustAmount(300000, '调整理由')
```

### 5. 对话框操作
```typescript
await approvalPage.waitForDialog()           // 等待对话框出现
await approvalPage.verifyDialogTitle('标题') // 验证对话框标题
await approvalPage.confirmDialog()           // 确认对话框
await approvalPage.cancelDialog()            // 取消对话框
await approvalPage.closeDialog()             // 关闭对话框（X按钮）
```

### 6. 表单验证
```typescript
await approvalPage.verifyButtonEnabled('reject', true)  // 验证按钮启用
await approvalPage.verifyValidationError('错误消息')     // 验证表单错误
```

### 7. 结果验证
```typescript
await approvalPage.verifySuccessMessage()              // 验证成功消息
await approvalPage.verifySuccessMessage('具体消息')     // 验证特定消息
await approvalPage.clickBackToWorkbench()              // 返回工作台
```

## 测试数据说明

### 核心测试数据
```typescript
CREDIT_APPROVAL_TEST_DATA = {
  // 申请信息
  applicationNumber: 'CR0000000001',
  applicantName: '客户甲',
  applicationAmount: 600000,

  // 规则判定
  totalRules: 9,
  passedRules: 7,
  exceptionRules: 2,

  // 预期结果
  expectedDecision: 'reject',
  rejectionReason: '收入水平交叉验证存在重大造假嫌疑'
}
```

### 规则详情
```typescript
CREDIT_APPROVAL_TEST_DATA.rules = {
  passed: [
    '个人基本信息完整性',
    '收入材料完整性',
    // ... 7个通过的规则
  ],
  exceptions: [
    '收入水平交叉验证',
    '还款能力综合评估'
  ]
}
```

## 最佳实践

### 1. 使用 Page Object 而非直接操作页面
```typescript
// ❌ 不推荐
await page.getByRole('button', { name: /拒绝/ }).click()
await page.getByRole('textbox', { name: /拒绝原因/ }).fill('reason')

// ✅ 推荐
await approvalPage.clickRejectButton()
await approvalPage.fillRejectionReason('reason')
```

### 2. 使用测试数据常量
```typescript
// ❌ 不推荐
await approvalPage.goto('CR0000000001')

// ✅ 推荐
await approvalPage.goto(CREDIT_APPROVAL_TEST_DATA.applicationNumber)
```

### 3. 链式调用提高可读性
```typescript
// 拒绝申请的完整流程
const approvalPage = new CreditApprovalPage(page)
await approvalPage.goto()
await approvalPage.verifyBasicInfo()
await approvalPage.verifyRuleResults()
await approvalPage.rejectWithReason('拒绝原因')
await approvalPage.verifySuccessMessage()
```

### 4. 使用语义化的验证方法
```typescript
// 验证按钮状态
await approvalPage.verifyButtonEnabled('reject', true)

// 验证表单错误
await approvalPage.verifyValidationError('请填写拒绝原因')

// 验证对话框标题
await approvalPage.verifyDialogTitle('确认拒绝')
```

## 调试技巧

### 1. 使用截图功能
```typescript
await approvalPage.takeScreenshot('before-reject')
await approvalPage.clickRejectButton()
await approvalPage.takeScreenshot('after-reject')
```

### 2. 使用元素定位器
```typescript
// 获取特定规则项
const ruleItem = approvalPage.getRuleItem('收入水平交叉验证')
await expect(ruleItem).toBeVisible()

// 获取特定材料项
const materialItem = approvalPage.getMaterialItem('银行流水')
await expect(materialItem).toBeVisible()
```

### 3. 等待时间配置
```typescript
import { TIMEOUTS } from '../helpers/credit-approval-data'

// 使用预定义的等待时间
await page.waitForTimeout(TIMEOUTS.short)   // 1秒
await page.waitForTimeout(TIMEOUTS.medium)  // 3秒
await page.waitForTimeout(TIMEOUTS.long)    // 5秒
```

## 扩展指南

### 添加新的页面操作
在 `CreditApprovalPage` 类中添加新方法：

```typescript
export class CreditApprovalPage {
  // ... existing code ...

  /**
   * 新的操作方法
   */
  async yourNewAction() {
    // 实现逻辑
  }
}
```

### 添加新的测试数据
在 `credit-approval-data.ts` 中添加常量：

```typescript
export const CREDIT_APPROVAL_TEST_DATA = {
  // ... existing data ...

  yourNewData: 'value'
} as const
```

### 添加新的选择器
在 `SELECTORS` 常量中添加：

```typescript
export const SELECTORS = {
  // ... existing selectors ...

  yourNewSelector: '[data-testid="your-element"]'
} as const
```

## 相关文档

- [Playwright 官方文档](https://playwright.dev)
- [Page Object Model 最佳实践](https://playwright.dev/docs/pom)

## 维护说明

**重要提醒：**
1. 测试数据应与 `docs/展示材料/` 目录保持一致
2. Page Object 方法应遵循单一职责原则
3. 所有新增方法都应添加 JSDoc 注释
4. 修改测试数据时需要同步更新相关测试用例
