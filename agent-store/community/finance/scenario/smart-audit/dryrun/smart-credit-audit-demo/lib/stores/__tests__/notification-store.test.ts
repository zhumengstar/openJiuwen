import { renderHook, act } from '@testing-library/react';
import { useNotificationStore } from '../notification-store';

describe('NotificationStore', () => {
  beforeEach(() => {
    const { result } = renderHook(() => useNotificationStore());
    act(() => {
      result.current.clearAll();
    });
  });

  it('should initialize with empty notifications', () => {
    const { result } = renderHook(() => useNotificationStore());
    expect(result.current.notifications).toEqual([]);
    expect(result.current.unreadCount).toBe(0);
  });

  it('should add notification', () => {
    const { result } = renderHook(() => useNotificationStore());

    act(() => {
      result.current.addNotification({
        title: '需要补件',
        message: '申请 CR0000000002 的银行流水材料被打回，请重新上传',
        type: 'warning',
        targetRole: 'customer_manager',
      });
    });

    expect(result.current.notifications).toHaveLength(1);
    expect(result.current.notifications[0].title).toBe('需要补件');
    expect(result.current.notifications[0].read).toBe(false);
    expect(result.current.unreadCount).toBe(1);
  });

  it('should mark notification as read', () => {
    const { result } = renderHook(() => useNotificationStore());

    let notificationId: string;
    act(() => {
      notificationId = result.current.addNotification({
        title: '测试通知',
        message: '测试消息',
        type: 'info',
        targetRole: 'review_specialist',
      });
    });

    expect(result.current.unreadCount).toBe(1);

    act(() => {
      result.current.markAsRead(notificationId);
    });

    expect(result.current.notifications[0].read).toBe(true);
    expect(result.current.unreadCount).toBe(0);
  });

  it('should mark all notifications as read', () => {
    const { result } = renderHook(() => useNotificationStore());

    act(() => {
      result.current.addNotification({
        title: '通知1',
        message: '消息1',
        type: 'info',
        targetRole: 'customer_manager',
      });
      result.current.addNotification({
        title: '通知2',
        message: '消息2',
        type: 'warning',
        targetRole: 'customer_manager',
      });
    });

    expect(result.current.unreadCount).toBe(2);

    act(() => {
      result.current.markAllAsRead();
    });

    expect(result.current.unreadCount).toBe(0);
    expect(result.current.notifications.every(n => n.read)).toBe(true);
  });

  it('should filter notifications by role', () => {
    const { result } = renderHook(() => useNotificationStore());

    act(() => {
      result.current.addNotification({
        title: '给客户经理',
        message: '消息1',
        type: 'info',
        targetRole: 'customer_manager',
      });
      result.current.addNotification({
        title: '给录审专员',
        message: '消息2',
        type: 'info',
        targetRole: 'review_specialist',
      });
    });

    const customerManagerNotifs = result.current.getNotificationsByRole('customer_manager');
    expect(customerManagerNotifs).toHaveLength(1);
    expect(customerManagerNotifs[0].title).toBe('给客户经理');

    const reviewSpecialistNotifs = result.current.getNotificationsByRole('review_specialist');
    expect(reviewSpecialistNotifs).toHaveLength(1);
    expect(reviewSpecialistNotifs[0].title).toBe('给录审专员');
  });

  it('should count unread notifications by role', () => {
    const { result } = renderHook(() => useNotificationStore());

    act(() => {
      result.current.addNotification({
        title: '给客户经理1',
        message: '消息1',
        type: 'info',
        targetRole: 'customer_manager',
      });
      result.current.addNotification({
        title: '给客户经理2',
        message: '消息2',
        type: 'info',
        targetRole: 'customer_manager',
      });
      result.current.addNotification({
        title: '给录审专员',
        message: '消息3',
        type: 'info',
        targetRole: 'review_specialist',
      });
    });

    expect(result.current.getUnreadCountByRole('customer_manager')).toBe(2);
    expect(result.current.getUnreadCountByRole('review_specialist')).toBe(1);
  });

  it('should remove notification', () => {
    const { result } = renderHook(() => useNotificationStore());

    let notificationId: string;
    act(() => {
      notificationId = result.current.addNotification({
        title: '测试通知',
        message: '测试消息',
        type: 'info',
        targetRole: 'customer_manager',
      });
    });

    expect(result.current.notifications).toHaveLength(1);

    act(() => {
      result.current.removeNotification(notificationId);
    });

    expect(result.current.notifications).toHaveLength(0);
  });

  it('should clear all notifications', () => {
    const { result } = renderHook(() => useNotificationStore());

    act(() => {
      result.current.addNotification({
        title: '通知1',
        message: '消息1',
        type: 'info',
        targetRole: 'customer_manager',
      });
      result.current.addNotification({
        title: '通知2',
        message: '消息2',
        type: 'warning',
        targetRole: 'review_specialist',
      });
    });

    expect(result.current.notifications).toHaveLength(2);

    act(() => {
      result.current.clearAll();
    });

    expect(result.current.notifications).toHaveLength(0);
    expect(result.current.unreadCount).toBe(0);
  });

  it('should handle notification with link', () => {
    const { result } = renderHook(() => useNotificationStore());

    act(() => {
      result.current.addNotification({
        title: '需要补件',
        message: '申请 CR0000000002 的银行流水材料被打回',
        type: 'warning',
        targetRole: 'customer_manager',
        link: '/material-upload?id=CR0000000002',
      });
    });

    expect(result.current.notifications[0].link).toBe('/material-upload?id=CR0000000002');
  });

  it('should sort notifications by createdAt descending', () => {
    const { result } = renderHook(() => useNotificationStore());

    act(() => {
      result.current.addNotification({
        title: '通知1',
        message: '消息1',
        type: 'info',
        targetRole: 'customer_manager',
      });
    });

    // store 用 unshift 插入头部，后添加的在最前
    act(() => {
      result.current.addNotification({
        title: '通知2',
        message: '消息2',
        type: 'info',
        targetRole: 'customer_manager',
      });
    });

    // Newer notification should be first
    expect(result.current.notifications[0].title).toBe('通知2');
    expect(result.current.notifications[1].title).toBe('通知1');
  });
});
