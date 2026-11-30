import { test, expect } from '@playwright/test';

test.describe('Notification System', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/');
  });

  test('should display notification badge with count', async ({ page }) => {
    // Check if notification bell icon is visible
    const notificationBell = page.getByRole('button', { name: /notification/i }).or(
      page.locator('button:has(svg[class*="lucide-bell"])')
    );
    await expect(notificationBell).toBeVisible();

    // Add a test notification via store
    await page.evaluate(() => {
      const { addNotification } = (window as any).useNotificationStore.getState();
      addNotification({
        title: '测试通知',
        message: '这是一条测试消息',
        type: 'info',
        targetRole: 'review_specialist',
      });
    });

    // Check if badge appears with count
    const badge = page.locator('[class*="badge"]').first();
    await expect(badge).toBeVisible();
  });

  test('should show notifications when clicking bell icon', async ({ page }) => {
    // Add test notifications
    await page.evaluate(() => {
      const { addNotification } = (window as any).useNotificationStore.getState();
      addNotification({
        title: '需要补件',
        message: '申请 CR0000000002 的银行流水材料被打回',
        type: 'warning',
        targetRole: 'review_specialist',
      });
    });

    // Click notification bell
    const notificationBell = page.locator('button:has(svg[class*="lucide-bell"])');
    await notificationBell.click();

    // Check if notification dropdown appears
    await expect(page.getByText('消息通知')).toBeVisible();
    await expect(page.getByText('需要补件')).toBeVisible();
    await expect(page.getByText('申请 CR0000000002 的银行流水材料被打回')).toBeVisible();
  });

  test('should mark notification as read when clicked', async ({ page }) => {
    // Add test notification
    await page.evaluate(() => {
      const { addNotification } = (window as any).useNotificationStore.getState();
      addNotification({
        title: '测试通知',
        message: '这是一条测试消息',
        type: 'info',
        targetRole: 'review_specialist',
      });
    });

    // Open notification dropdown
    const notificationBell = page.locator('button:has(svg[class*="lucide-bell"])');
    await notificationBell.click();

    // Click on the notification
    await page.getByText('测试通知').click();

    // Verify the notification is marked as read (blue dot should disappear)
    const unreadIndicator = page.locator('.bg-blue-500.rounded-full');
    await expect(unreadIndicator).not.toBeVisible();
  });

  test('should mark all notifications as read', async ({ page }) => {
    // Add multiple test notifications
    await page.evaluate(() => {
      const { addNotification } = (window as any).useNotificationStore.getState();
      addNotification({
        title: '通知1',
        message: '消息1',
        type: 'info',
        targetRole: 'review_specialist',
      });
      addNotification({
        title: '通知2',
        message: '消息2',
        type: 'warning',
        targetRole: 'review_specialist',
      });
    });

    // Open notification dropdown
    const notificationBell = page.locator('button:has(svg[class*="lucide-bell"])');
    await notificationBell.click();

    // Click "Mark all as read" button
    await page.getByRole('button', { name: /全部已读/i }).click();

    // Verify badge count is 0 or not visible
    const badge = page.locator('[class*="badge"]').first();
    await expect(badge).not.toBeVisible();
  });

  test('should remove notification when clicking X button', async ({ page }) => {
    // Add test notification
    await page.evaluate(() => {
      const { addNotification } = (window as any).useNotificationStore.getState();
      addNotification({
        title: '要删除的通知',
        message: '这条通知将被删除',
        type: 'info',
        targetRole: 'review_specialist',
      });
    });

    // Open notification dropdown
    const notificationBell = page.locator('button:has(svg[class*="lucide-bell"])');
    await notificationBell.click();

    // Hover over notification to show X button
    const notification = page.getByText('要删除的通知');
    await notification.hover();

    // Click X button
    const deleteButton = page.locator('button:has(svg[class*="lucide-x"])').first();
    await deleteButton.click();

    // Verify notification is removed
    await expect(page.getByText('要删除的通知')).not.toBeVisible();
  });

  test('should show different notifications for different roles', async ({ page }) => {
    // Add notifications for different roles
    await page.evaluate(() => {
      const { addNotification } = (window as any).useNotificationStore.getState();
      addNotification({
        title: '给客户经理',
        message: '客户经理的消息',
        type: 'info',
        targetRole: 'customer_manager',
      });
      addNotification({
        title: '给录审专员',
        message: '录审专员的消息',
        type: 'info',
        targetRole: 'review_specialist',
      });
    });

    // Open notification dropdown (current role is review_specialist)
    const notificationBell = page.locator('button:has(svg[class*="lucide-bell"])');
    await notificationBell.click();

    // Should see review_specialist notification
    await expect(page.getByText('给录审专员')).toBeVisible();

    // Should NOT see customer_manager notification
    await expect(page.getByText('给客户经理')).not.toBeVisible();

    // Close dropdown
    await page.keyboard.press('Escape');

    // Switch to customer manager role
    const roleSwitcher = page.locator('button:has-text("RFV")');
    await roleSwitcher.click();
    await page.getByText('MJU').click();

    // Open notification dropdown again
    await notificationBell.click();

    // Now should see customer_manager notification
    await expect(page.getByText('给客户经理')).toBeVisible();

    // Should NOT see review_specialist notification
    await expect(page.getByText('给录审专员')).not.toBeVisible();
  });

  test('should trigger notification on role switch', async ({ page }) => {
    // Simulate material rejection by review specialist
    await page.evaluate(() => {
      const { addNotification } = (window as any).useNotificationStore.getState();
      addNotification({
        title: '需要补件',
        message: '申请 CR0000000002 的银行流水材料被打回，请重新上传',
        type: 'warning',
        targetRole: 'customer_manager',
      });
    });

    // Switch to customer manager role
    const roleSwitcher = page.locator('button:has-text("RFV")');
    await roleSwitcher.click();
    await page.getByText('MJU').click();

    // Wait for toast notification to appear
    await expect(page.getByText('需要补件')).toBeVisible({ timeout: 3000 });
    await expect(page.getByText(/申请 CR0000000002/)).toBeVisible();
  });

  test('should display empty state when no notifications', async ({ page }) => {
    // Clear all notifications
    await page.evaluate(() => {
      const { clearAll } = (window as any).useNotificationStore.getState();
      clearAll();
    });

    // Open notification dropdown
    const notificationBell = page.locator('button:has(svg[class*="lucide-bell"])');
    await notificationBell.click();

    // Should show empty state
    await expect(page.getByText('暂无消息')).toBeVisible();
  });

  test('should navigate to link when notification has link', async ({ page }) => {
    // Add notification with link
    await page.evaluate(() => {
      const { addNotification } = (window as any).useNotificationStore.getState();
      addNotification({
        title: '需要补件',
        message: '申请 CR0000000002 的银行流水材料被打回',
        type: 'warning',
        targetRole: 'review_specialist',
        link: '/material-upload?id=CR0000000002',
      });
    });

    // Open notification dropdown
    const notificationBell = page.locator('button:has(svg[class*="lucide-bell"])');
    await notificationBell.click();

    // Click notification
    await page.getByText('需要补件').click();

    // Should navigate to the link
    await expect(page).toHaveURL(/\/material-upload\?id=CR0000000002/);
  });
});
