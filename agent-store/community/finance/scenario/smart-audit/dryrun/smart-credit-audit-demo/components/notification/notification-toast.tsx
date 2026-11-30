"use client"

import { useEffect } from 'react';
import { useNotificationStore } from '@/lib/stores/notification-store';
import { useAuthStore } from '@/lib/stores/auth-store';
import { useToast } from '@/hooks/use-toast';
import { useRouter } from 'next/navigation';

// Map auth-store roles to notification target roles
const roleMap: Record<string, string> = {
  account_manager: 'customer_manager',
  reviewer: 'review_specialist',
  approver: 'approval_expert',
  rule_manager: 'business_expert',
};

export function NotificationToast() {
  const { toast } = useToast();
  const router = useRouter();
  const currentUser = useAuthStore((state) => state.currentUser);
  const notifications = useNotificationStore((state) => state.notifications);
  const markAsRead = useNotificationStore((state) => state.markAsRead);

  const currentRole = currentUser ? roleMap[currentUser.role] : null;

  useEffect(() => {
    // Get unread notifications for current role
    const roleNotifications = notifications.filter(
      (n) => n.targetRole === currentRole && !n.read
    );

    // Show toast for the most recent unread notification
    if (roleNotifications.length > 0) {
      const latestNotification = roleNotifications[0];

      const iconPrefix = {
        info: 'ℹ️',
        success: '✅',
        warning: '⚠️',
        error: '❌',
      }[latestNotification.type];

      toast({
        title: `${iconPrefix} ${latestNotification.title}`,
        description: latestNotification.message,
        action: latestNotification.link ? (
          <button
            onClick={() => {
              markAsRead(latestNotification.id);
              router.push(latestNotification.link!);
            }}
            className="text-sm font-medium text-primary hover:underline"
          >
            查看详情
          </button>
        ) : undefined,
      });

      // Auto mark as read after showing toast
      setTimeout(() => {
        markAsRead(latestNotification.id);
      }, 3000);
    }
  }, [currentRole, notifications, toast, markAsRead, router]);

  return null;
}
