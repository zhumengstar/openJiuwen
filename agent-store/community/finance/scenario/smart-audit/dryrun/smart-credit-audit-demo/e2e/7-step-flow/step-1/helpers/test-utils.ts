/**
 * Utility functions for E2E tests
 */

import { type Page } from '@playwright/test';
import { selectors } from './selectors';

/**
 * Wait for page to be fully ready
 * Waits for network idle + 300ms for animations
 * @param page - Playwright page object
 */
export async function waitForPageReady(page: Page): Promise<void> {
  await page.waitForLoadState('networkidle');
  await page.waitForTimeout(300); // Wait for animations
}

/**
 * Reset page to home and wait for ready
 * @param page - Playwright page object
 */
export async function resetPage(page: Page): Promise<void> {
  await page.goto('/');
  await waitForPageReady(page);
}

/**
 * Switch to a specific role
 * @param page - Playwright page object
 * @param roleName - Role name to switch to
 */
export async function switchRole(page: Page, roleName: string): Promise<void> {
  // Click user dropdown
  await page.click(selectors.header.userDropdown);

  // Hover over "切换角色" to show submenu
  await page.hover(selectors.roleSwitcher.trigger);

  // Wait a bit for submenu to appear
  await page.waitForTimeout(200);

  // Click the role
  let roleSelector: string;
  switch (roleName) {
    case '客户经理':
    case 'MJU':
      roleSelector = selectors.roleSwitcher.customerManager;
      break;
    case '录审专员':
    case 'RFV':
      roleSelector = selectors.roleSwitcher.reviewSpecialist;
      break;
    case '审批专家':
    case 'YHN':
      roleSelector = selectors.roleSwitcher.approvalExpert;
      break;
    case '业务专家':
    case '员工甲':
      roleSelector = selectors.roleSwitcher.businessExpert;
      break;
    default:
      throw new Error(`Unknown role: ${roleName}`);
  }

  await page.click(roleSelector);

  // Wait for role switch to complete
  await waitForPageReady(page);
}
