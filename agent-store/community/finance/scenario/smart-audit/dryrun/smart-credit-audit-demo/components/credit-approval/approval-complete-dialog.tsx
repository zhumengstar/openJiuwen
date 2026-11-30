/**
 * Approval Complete Dialog Component
 *
 * Dialog shown after approval decision is submitted successfully.
 * Displays:
 * - Approval result (Approved/Rejected/Adjusted)
 * - Applicant information
 * - Approver and timestamp
 * - Next steps guidance
 * - Return to homepage button
 */

'use client'

import { useRouter } from 'next/navigation'
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { Button } from '@/components/ui/button'

export interface ApprovalResult {
  decision: 'approved' | 'rejected' | 'adjusted'
  applicantName: string
  applicationNumber: string
  applicationAmount: number
  approver: string
  approvalTime: string
  adjustedAmount?: number
  adjustedTerm?: number
}

export interface ApprovalCompleteDialogProps {
  open: boolean
  onClose: () => void
  result: ApprovalResult | null
}

const DECISION_LABELS: Record<string, { label: string; color: string; icon: string }> = {
  approved: {
    label: '已批准',
    color: 'text-green-600',
    icon: '✓',
  },
  rejected: {
    label: '已拒绝',
    color: 'text-red-600',
    icon: '✗',
  },
  adjusted: {
    label: '已调整批准',
    color: 'text-blue-600',
    icon: '↻',
  },
}

export function ApprovalCompleteDialog({ open, onClose, result }: ApprovalCompleteDialogProps) {
  const router = useRouter()

  if (!result) return null

  const decisionInfo = DECISION_LABELS[result.decision] || DECISION_LABELS.rejected

  const handleReturnHome = () => {
    onClose()
    router.push('/')
  }

  return (
    <Dialog open={open} onOpenChange={onClose}>
      <DialogContent className="max-w-lg">
        <DialogHeader>
          <DialogTitle>审批完成</DialogTitle>
        </DialogHeader>

        <div className="space-y-6 mt-4">
          {/* Decision Result */}
          <div className="text-center py-6 bg-gray-50 rounded-lg">
            <div className={`text-5xl mb-3 ${decisionInfo.color}`}>{decisionInfo.icon}</div>
            <div className={`text-2xl font-semibold mb-2 ${decisionInfo.color}`}>
              {decisionInfo.label}
            </div>
            <div className="text-sm text-gray-600">审批决定已成功提交</div>
          </div>

          {/* Application Details */}
          <div className="space-y-3 bg-gray-50 p-4 rounded-md">
            <div className="flex justify-between text-sm">
              <span className="text-gray-600">申请人：</span>
              <span className="font-medium text-gray-900">{result.applicantName}</span>
            </div>
            <div className="flex justify-between text-sm">
              <span className="text-gray-600">申请编号：</span>
              <span className="font-medium text-gray-900">{result.applicationNumber}</span>
            </div>
            <div className="flex justify-between text-sm">
              <span className="text-gray-600">申请金额：</span>
              <span className="font-medium text-gray-900">
                {result.applicationAmount.toLocaleString('zh-CN')}元
              </span>
            </div>
            {result.decision === 'adjusted' && result.adjustedAmount && (
              <>
                <div className="flex justify-between text-sm">
                  <span className="text-gray-600">调整后金额：</span>
                  <span className="font-medium text-blue-600">
                    {result.adjustedAmount.toLocaleString('zh-CN')}元
                  </span>
                </div>
                {result.adjustedTerm && (
                  <div className="flex justify-between text-sm">
                    <span className="text-gray-600">调整后期限：</span>
                    <span className="font-medium text-blue-600">{result.adjustedTerm}个月</span>
                  </div>
                )}
              </>
            )}
          </div>

          {/* Approval Info */}
          <div className="space-y-2 text-sm text-gray-600">
            <div>
              审批人：<span className="text-gray-900">{result.approver}</span>
            </div>
            <div>
              审批时间：<span className="text-gray-900">{result.approvalTime}</span>
            </div>
          </div>

          {/* Next Steps Guidance */}
          <div className="bg-blue-50 border border-blue-200 rounded-md p-4">
            <div className="text-sm font-medium text-blue-900 mb-2">后续流程</div>
            <div className="text-sm text-blue-700 space-y-1">
              {result.decision === 'rejected' && (
                <>
                  <p>• 系统将自动通知客户经理审批结果</p>
                  <p>• 客户经理可联系申请人说明拒绝原因</p>
                  <p>• 申请人可在补充材料后重新提交申请</p>
                </>
              )}
              {result.decision === 'approved' && (
                <>
                  <p>• 系统将自动进入放款流程</p>
                  <p>• 放款专员将在1-3个工作日内完成放款</p>
                  <p>• 申请人将收到放款成功通知</p>
                </>
              )}
              {result.decision === 'adjusted' && (
                <>
                  <p>• 系统将自动通知客户经理审批结果</p>
                  <p>• 客户经理需联系申请人确认调整后的方案</p>
                  <p>• 申请人确认后将进入放款流程</p>
                </>
              )}
            </div>
          </div>

          {/* Action Buttons */}
          <div className="flex justify-end gap-3 pt-4 border-t">
            <Button onClick={onClose} variant="outline">
              关闭
            </Button>
            <Button onClick={handleReturnHome} className="bg-blue-600 hover:bg-blue-700">
              返回工作台
            </Button>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  )
}
