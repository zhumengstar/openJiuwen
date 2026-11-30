/**
 * 校验项组件
 * 显示单个校验规则的结果
 */

import { Button } from '@/components/ui/button'
import type { ValidationItem as ValidationItemType } from '@/types/validation'

interface ValidationItemProps {
  item: ValidationItemType
  onUpdateMaterial?: () => void
}

export function ValidationItem({ item, onUpdateMaterial }: ValidationItemProps) {
  const isPassed = item.validationStatus === 'passed'

  // 获取校验结果说明
  const getResultText = () => {
    if (!isPassed && item.failureReason) {
      return item.failureReason
    }
    if (isPassed && item.reason) {
      return item.reason
    }
    // 默认文案
    if (isPassed) {
      return '校验通过，材料符合要求'
    }
    return '校验不通过'
  }

  return (
    <div
      className={`rounded-lg border p-4 ${
        !isPassed
          ? 'border-red-300 bg-red-50/50'
          : 'border-gray-200 bg-white'
      }`}
    >
      {/* 标题行：状态图标 + 状态文字 + 规则名称 + 更新材料按钮（失败时） */}
      <div className="flex items-center justify-between mb-3">
        <div className="flex items-center gap-2">
          <span className={`text-sm font-medium px-2 py-0.5 rounded ${
            isPassed
              ? 'bg-green-100 text-green-700'
              : 'bg-red-100 text-red-700'
          }`}>
            {isPassed ? '✅ 通过' : '❌ 不通过'}
          </span>
          <span className="font-medium text-gray-900">
            {item.ruleName}
          </span>
        </div>
        {!isPassed && onUpdateMaterial && (
          <Button
            variant="default"
            size="sm"
            onClick={onUpdateMaterial}
            data-testid="update-material-button"
            className="h-8 px-4 text-xs bg-orange-500 text-white hover:bg-orange-600 border-0 shadow-sm font-medium"
          >
            更新材料
          </Button>
        )}
      </div>

      {/* 影响页码（仅失败时显示）- 高亮展示 */}
      {!isPassed && item.affectedPages && item.affectedPages.length > 0 && (
        <div className="mb-3 inline-flex items-center gap-1 bg-orange-100 text-orange-700 px-3 py-1.5 rounded-md text-sm font-medium">
          <span>⚠️</span>
          <span>影响页码:</span>
          <span className="font-bold">{item.affectedPages.map(page => `第${page}页`).join('、')}</span>
        </div>
      )}

      {/* 校验结果说明 */}
      <div className="text-sm text-gray-600 leading-relaxed">
        <span className="text-gray-500 font-medium">校验结果: </span>
        {getResultText()}
      </div>
    </div>
  )
}
