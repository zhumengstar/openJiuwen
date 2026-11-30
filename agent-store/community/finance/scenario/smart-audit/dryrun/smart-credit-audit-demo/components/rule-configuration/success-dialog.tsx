'use client'

import { useRouter } from 'next/navigation'
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogFooter
} from '@/components/ui/dialog'
import { Button } from '@/components/ui/button'
import type { EnableResult } from '@/lib/types/rule-configuration'

interface SuccessDialogProps {
  open: boolean
  result: EnableResult | null
  onClose: () => void
}

export function SuccessDialog({ open, result, onClose }: SuccessDialogProps) {
  const router = useRouter()

  if (!result) return null

  const formatDateTime = (isoString: string) => {
    const date = new Date(isoString)
    return date.toLocaleString('zh-CN', {
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hour12: false
    })
  }

  const handleBackToHome = () => {
    onClose()
    router.push('/')
  }

  return (
    <Dialog open={open} onOpenChange={onClose}>
      <DialogContent className="max-w-md">
        <DialogHeader>
          <DialogTitle className="text-center text-xl">
            ✅ 规则启用成功
          </DialogTitle>
        </DialogHeader>

        <div className="py-4 space-y-3 text-sm">
          <div className="flex gap-2">
            <span className="text-gray-600 shrink-0">政策来源：</span>
            <span className="font-medium">{result.policySource}</span>
          </div>
          <div className="flex gap-2">
            <span className="text-gray-600 shrink-0">启用时间：</span>
            <span className="font-medium">
              {formatDateTime(result.enabledAt)}
            </span>
          </div>
          <div className="flex gap-2">
            <span className="text-gray-600 shrink-0">操作人员：</span>
            <span className="font-medium">{result.operator}</span>
          </div>

          <div className="mt-4 p-4 border border-gray-200 rounded-md bg-gray-50">
            <h4 className="font-medium mb-2">📋 已启用规则汇总</h4>
            <div className="space-y-1 text-sm">
              <div>· 审核要点：{result.auditPointsCount} 个</div>
              <div>· 审批规则：{result.rulesCount} 条</div>
              <div className="mt-2 pt-2 border-t border-gray-300">
                适用范围：<span className="font-medium">{result.applicableScope}</span>
              </div>
            </div>
          </div>
        </div>

        <DialogFooter>
          <Button onClick={handleBackToHome} className="w-full">返回工作台</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
