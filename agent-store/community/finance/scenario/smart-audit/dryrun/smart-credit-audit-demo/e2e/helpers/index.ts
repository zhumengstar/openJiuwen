/**
 * E2E测试辅助工具统一导出
 *
 * 简化导入路径，从其他测试文件中只需：
 * import { CreditApprovalPage, CREDIT_APPROVAL_TEST_DATA } from '../helpers'
 */

// Page Object Models
export { CreditApprovalPage, createCreditApprovalPage } from './credit-approval-actions'

// Test Data
export {
  CREDIT_APPROVAL_TEST_DATA,
  ROUTES,
  SELECTORS,
  TIMEOUTS
} from './credit-approval-data'

// Legacy helpers (for backward compatibility)
export * from './auth'
export * from './test-data'
