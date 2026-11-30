import { useNotificationStore } from '@/lib/stores/notification-store';

/**
 * Notification trigger scenarios for the credit review demo
 */
export const notificationTriggers = {
  /**
   * Trigger when material is rejected by review specialist
   * Sends notification to customer manager
   */
  materialRejected: (applicationId: string, materialType: string, reason: string) => {
    const { addNotification } = useNotificationStore.getState();

    addNotification({
      title: '需要补件',
      message: `申请 ${applicationId} 的${materialType}材料被打回，原因：${reason}`,
      type: 'warning',
      targetRole: 'customer_manager',
      link: `/material-upload?id=${applicationId}`,
    });
  },

  /**
   * Trigger when customer manager completes material supplement
   * Sends notification to review specialist
   */
  materialSupplemented: (applicationId: string, materialType: string) => {
    const { addNotification } = useNotificationStore.getState();

    addNotification({
      title: '请二次审核',
      message: `申请 ${applicationId} 的${materialType}材料已补充完成，请进行二次审核`,
      type: 'info',
      targetRole: 'review_specialist',
      link: `/material-review?id=${applicationId}`,
    });
  },

  /**
   * Trigger when material review is approved
   * Sends notification to approval expert
   */
  materialApproved: (applicationId: string, applicantName: string) => {
    const { addNotification } = useNotificationStore.getState();

    addNotification({
      title: '新的审批任务',
      message: `申请人 ${applicantName} 的申请 ${applicationId} 材料审核通过，请进行审批`,
      type: 'success',
      targetRole: 'approval_expert',
      link: `/approval?id=${applicationId}`,
    });
  },

  /**
   * Trigger when approval decision is made
   * Sends notification to customer manager
   */
  approvalCompleted: (
    applicationId: string,
    applicantName: string,
    approved: boolean,
    amount?: number
  ) => {
    const { addNotification } = useNotificationStore.getState();

    addNotification({
      title: approved ? '审批通过' : '审批拒绝',
      message: approved
        ? `申请人 ${applicantName} 的申请 ${applicationId} 已审批通过，批准金额：${amount}元`
        : `申请人 ${applicantName} 的申请 ${applicationId} 审批未通过`,
      type: approved ? 'success' : 'error',
      targetRole: 'customer_manager',
      link: `/application-detail?id=${applicationId}`,
    });
  },

  /**
   * Trigger when business expert updates validation rules
   * Sends notification to review specialist
   */
  rulesUpdated: (ruleType: string) => {
    const { addNotification } = useNotificationStore.getState();

    addNotification({
      title: '规则已更新',
      message: `${ruleType}校验规则已更新，新提交的材料将应用新规则`,
      type: 'info',
      targetRole: 'review_specialist',
    });
  },

  /**
   * Trigger when system detects anomaly
   * Sends notification to business expert
   */
  anomalyDetected: (applicationId: string, anomalyType: string) => {
    const { addNotification } = useNotificationStore.getState();

    addNotification({
      title: '异常检测',
      message: `申请 ${applicationId} 检测到异常：${anomalyType}，建议调整规则阈值`,
      type: 'warning',
      targetRole: 'business_expert',
      link: `/rule-config?highlight=${anomalyType}`,
    });
  },
};

/**
 * Hook to easily access notification triggers
 */
export function useNotificationTriggers() {
  return notificationTriggers;
}
