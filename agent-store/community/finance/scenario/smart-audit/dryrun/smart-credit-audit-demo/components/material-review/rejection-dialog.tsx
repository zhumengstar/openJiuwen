/**
 * 打回补件对话框
 * 显示AI生成的打回原因，并允许用户编辑
 */

'use client'

import { useState, useEffect } from 'react'
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogFooter,
  DialogDescription,
} from '@/components/ui/dialog'
import { Button } from '@/components/ui/button'
import { Textarea } from '@/components/ui/textarea'
import { Badge } from '@/components/ui/badge'
import { Bot } from 'lucide-react'
import { generateAiRejectionReason } from '@/lib/utils/ai-reason-generator'
import type { RejectionDialogProps } from '@/types/validation'

export function RejectionDialog({
  open,
  onClose,
  onConfirm,
  materialName,
  validationItems,
}: RejectionDialogProps) {
  const [reason, setReason] = useState('')
  const [isSubmitting, setIsSubmitting] = useState(false)

  // 当对话框打开时，生成AI原因
  useEffect(() => {
    if (open) {
      const aiReason = generateAiRejectionReason(validationItems, materialName)
      setReason(aiReason)
    }
  }, [open, validationItems, materialName])

  const handleConfirm = async () => {
    if (!reason.trim()) {
      return
    }

    setIsSubmitting(true)
    try {
      await onConfirm(reason)
    } finally {
      setIsSubmitting(false)
    }
  }

  const handleCancel = () => {
    setReason('')
    onClose()
  }

  return (
    <Dialog open={open} onOpenChange={(open) => !open && handleCancel()}>
      <DialogContent className="sm:max-w-[600px]">
        <DialogHeader>
          <DialogTitle className="text-xl">
            打回材料: {materialName}
          </DialogTitle>
          <DialogDescription>
            请确认或编辑打回原因，系统将通知客户经理重新上传材料
          </DialogDescription>
        </DialogHeader>

        <div className="space-y-4 py-4">
          {/* AI 生成标识 */}
          <div className="flex items-center gap-2">
            <Badge variant="secondary" className="gap-1">
              <Bot className="w-3 h-3" />
              🤖 AI生成
            </Badge>
            <span className="text-xs text-muted-foreground">
              系统已根据校验结果自动生成打回原因，您可以编辑修改
            </span>
          </div>

          {/* 打回原因编辑区 */}
          <div className="space-y-2">
            <label className="text-sm font-medium">打回原因</label>
            <Textarea
              value={reason}
              onChange={(e) => setReason(e.target.value)}
              placeholder="请输入打回原因..."
              rows={10}
              className="resize-none"
            />
            <p className="text-xs text-muted-foreground">
              {reason.length} 字符
            </p>
          </div>
        </div>

        <DialogFooter>
          <Button
            variant="outline"
            onClick={handleCancel}
            disabled={isSubmitting}
          >
            取消
          </Button>
          <Button
            onClick={handleConfirm}
            disabled={!reason.trim() || isSubmitting}
          >
            {isSubmitting ? '提交中...' : '确认打回'}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  )
}
