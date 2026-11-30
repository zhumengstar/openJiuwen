'use client'

import { useState } from 'react'
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { Textarea } from '@/components/ui/textarea'
import { Button } from '@/components/ui/button'
import { Alert, AlertDescription } from '@/components/ui/alert'
import { ExceptionRule } from '@/types/credit-approval'

interface RiskOverrideDialogProps {
  open: boolean
  onClose: () => void
  onConfirm: (overrideReason: string) => void
  exceptions: ExceptionRule[]
  applicantName: string
  applicationNumber: string
  applicationAmount: number
}

export function RiskOverrideDialog({
  open,
  onClose,
  onConfirm,
  exceptions,
  applicantName,
  applicationNumber,
  applicationAmount,
}: RiskOverrideDialogProps) {
  const [overrideReason, setOverrideReason] = useState('')
  const [error, setError] = useState('')

  const handleConfirm = () => {
    if (!overrideReason.trim()) {
      setError('覆盖理由不能为空，请说明为何判断AI判定结果不准确')
      return
    }
    onConfirm(overrideReason)
  }

  const handleClose = () => {
    setOverrideReason('')
    setError('')
    onClose()
  }

  return (
    <Dialog open={open} onOpenChange={handleClose}>
      <DialogContent className="max-w-2xl">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">⚠️ 风险覆盖确认</DialogTitle>
        </DialogHeader>

        <div className="space-y-4">
          {/* 申请人信息 */}
          <div>
            <div className="text-sm text-gray-600">
              申请人：{applicantName} ({applicationNumber})
            </div>
            <div className="text-sm text-gray-600">
              申请金额：{applicationAmount.toLocaleString('zh-CN')}元
            </div>
          </div>

          {/* 需要覆盖的异常列表 */}
          <div>
            <div className="text-sm font-medium text-gray-700 mb-2">
              您正在覆盖AI的风险判定结果：
            </div>
            <div className="space-y-2">
              {exceptions.map((exception, index) => (
                <div
                  key={index}
                  className="bg-red-50 border border-red-200 rounded-md p-3 text-sm"
                >
                  <div className="flex items-start gap-2">
                    <span className="text-red-600 font-medium">⛔</span>
                    <div>
                      <span className="font-medium text-red-700">
                        {exception.severity}异常：{exception.audit_point}
                      </span>
                      <span className="text-gray-700 ml-2">- {exception.conclusion}</span>
                    </div>
                  </div>
                </div>
              ))}
            </div>
          </div>

          {/* 覆盖理由（必填） */}
          <div>
            <label className="text-sm font-medium text-gray-700 mb-2 block">
              覆盖理由（必填）<span className="text-red-600">*</span>：
            </label>
            <Textarea
              value={overrideReason}
              onChange={(e) => {
                setOverrideReason(e.target.value)
                setError('')
              }}
              className={`w-full min-h-[120px] ${error ? 'border-red-500' : ''}`}
              placeholder="请详细说明为何判断AI判定结果不准确，以及通过的依据..."
              aria-label="覆盖理由"
            />
            {error && <p className="text-sm text-red-600 mt-1">{error}</p>}
          </div>

          {/* 警告提示 */}
          <Alert variant="warning">
            <AlertDescription>
              ⚠️ 此操作将记录在审批日志中，并标记为"人工覆盖AI判定"
            </AlertDescription>
          </Alert>

          {/* 操作按钮 */}
          <div className="flex justify-end gap-3">
            <Button variant="outline" onClick={handleClose}>
              取消
            </Button>
            <Button
              onClick={handleConfirm}
              className="bg-amber-600 hover:bg-amber-700 text-white"
            >
              确认覆盖并通过
            </Button>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  )
}
