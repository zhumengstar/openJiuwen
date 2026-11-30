'use client'

import { Button } from '@/components/ui/button'
import { Loader2 } from 'lucide-react'

interface ActionButtonsProps {
  onReject: () => void
  onApprove: () => void
  disabled?: boolean
  isLoading?: boolean
  workflowSteps?: {
    parsingConfirmed: boolean
    validationReviewed: boolean
  }
}

/**
 * 底部操作栏
 * position: fixed, bottom: 0, left: 240px, right: 0
 * height: 72px
 * 左侧: 步骤进度指示器
 * 右侧: 打回补件 + 审核确认 按钮
 */
export function ActionButtons({
  onReject,
  onApprove,
  disabled = false,
  isLoading = false,
  workflowSteps = { parsingConfirmed: false, validationReviewed: false }
}: ActionButtonsProps) {
  return (
    <div
      className="fixed bottom-0 left-[240px] right-0 h-[72px] bg-white border-t-2 border-gray-200 shadow-[0_-2px_8px_rgba(0,0,0,0.05)] px-8 flex items-center justify-between z-[46]"
      data-testid="bottom-action-bar"
    >
      {/* Left: Step Progress Indicators */}
      <div className="flex items-center gap-4">
        <div className="flex items-center gap-2" data-testid="step-indicator-1">
          <span
            className={`text-xl leading-none ${
              workflowSteps.parsingConfirmed ? 'text-green-600' : 'text-gray-400'
            }`}
            data-testid="step-1-icon"
          >
            {workflowSteps.parsingConfirmed ? '✓' : '○'}
          </span>
          <span
            className={`text-sm font-medium ${
              workflowSteps.parsingConfirmed ? 'text-green-600' : 'text-gray-500'
            }`}
          >
            1.解析结果
          </span>
        </div>
        <div className="flex items-center gap-2" data-testid="step-indicator-2">
          <span
            className={`text-xl leading-none ${
              workflowSteps.validationReviewed ? 'text-green-600' : 'text-gray-400'
            }`}
            data-testid="step-2-icon"
          >
            {workflowSteps.validationReviewed ? '✓' : '○'}
          </span>
          <span
            className={`text-sm font-medium ${
              workflowSteps.validationReviewed ? 'text-green-600' : 'text-gray-500'
            }`}
          >
            2.校验结论
          </span>
        </div>
      </div>

      {/* Right: Action Buttons */}
      <div className="flex items-center gap-3">
        <Button
          variant="outline"
          onClick={onReject}
          disabled={disabled || isLoading}
          className="h-10 px-6 text-sm font-semibold text-red-500 border-2 border-red-500 bg-white hover:bg-red-50 hover:border-red-600 hover:text-red-600 rounded-lg disabled:opacity-50 disabled:bg-gray-50 disabled:border-gray-200 disabled:text-gray-400 disabled:cursor-not-allowed transition-all"
        >
          ↩ 打回补件
        </Button>
        <Button
          onClick={onApprove}
          disabled={disabled || isLoading}
          className="h-10 px-6 text-sm font-semibold text-white bg-blue-500 hover:bg-blue-600 rounded-lg shadow-[0_2px_4px_rgba(59,130,246,0.2)] hover:shadow-[0_4px_8px_rgba(59,130,246,0.3)] hover:-translate-y-px disabled:opacity-60 disabled:bg-gray-400 disabled:shadow-none disabled:cursor-not-allowed disabled:translate-y-0 transition-all"
        >
          {isLoading && <Loader2 className="mr-2 h-4 w-4 animate-spin" />}
          ✓ 审核确认
        </Button>
      </div>
    </div>
  )
}
