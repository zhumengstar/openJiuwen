/**
 * StreamingAuditCard Component
 *
 * Single streaming audit card that integrates ThinkingDisplay and AuditResultCard.
 *
 * Features:
 * - Card title display
 * - Integrated ThinkingDisplay (thinking process)
 * - Integrated AuditResultCard (final result)
 * - Show/hide toggle button
 * - Status indicator
 */

'use client'

import { useState, useEffect } from 'react'
import { ThinkingDisplay } from './thinking-display'
import { AuditResultCard } from './audit-result-card'
import type { RuleResult } from '@/types/credit-approval'

export type StreamingStatus = 'pending' | 'thinking' | 'processing' | 'completed' | 'error'

interface StreamingAuditCardProps {
  title: string
  auditPoint: string
  thinkingMessages: string[]
  rules?: RuleResult[]
  status?: StreamingStatus
  initialExpanded?: boolean
  onThinkingComplete?: () => void
  onClose?: () => void
}

export function StreamingAuditCard({
  title,
  auditPoint,
  thinkingMessages,
  rules,
  status = 'pending',
  initialExpanded = false,
  onThinkingComplete,
  onClose
}: StreamingAuditCardProps) {
  const [isThinkingVisible, setIsThinkingVisible] = useState(initialExpanded) // 使用 initialExpanded 参数控制默认状态
  const [isResultVisible, setIsResultVisible] = useState(false)
  const [isCardExpanded, setIsCardExpanded] = useState(true) // 卡片默认展开

  // 同步 external prop 变化到本地状态
  useEffect(() => {
    setIsThinkingVisible(initialExpanded)
  }, [initialExpanded])

  // Auto-show result when rules are available and status is completed
  const hasResult = rules && rules.length > 0
  const isCompleted = status === 'completed'

  // Status indicator colors
  const statusColors = {
    pending: 'bg-gray-300',
    thinking: 'bg-blue-500 animate-pulse',
    processing: 'bg-yellow-500 animate-pulse',
    completed: 'bg-green-500',
    error: 'bg-red-500'
  }

  // Status text
  const statusText = {
    pending: '等待中',
    thinking: '思考中',
    processing: '处理中',
    completed: '已完成',
    error: '错误'
  }

  return (
    <div className="border border-gray-200 rounded-lg bg-white shadow-sm transition-all duration-300">
      {/* Card Header */}
      <div className="flex items-center justify-between px-6 py-4 border-b border-gray-200">
        <div className="flex items-center gap-3">
          {/* Status Indicator */}
          <div className={`w-3 h-3 rounded-full ${statusColors[status]}`} />

          {/* Title */}
          <h3 className="text-base font-semibold text-gray-900">{title}</h3>

          {/* Status Text */}
          <span className="text-sm text-gray-500">
            {statusText[status]}
          </span>
        </div>

        {/* Action Buttons */}
        <div className="flex items-center gap-2">
          {/* Toggle Thinking Button */}
          {thinkingMessages.length > 0 && (
            <button
              onClick={() => setIsThinkingVisible(!isThinkingVisible)}
              className="px-3 py-1.5 text-sm font-medium text-blue-600 hover:text-blue-700 hover:bg-blue-50 rounded-md transition-colors"
              aria-label={isThinkingVisible ? '隐藏思考过程' : '显示思考过程'}
            >
              {isThinkingVisible ? '隐藏思考' : '显示思考'}
            </button>
          )}

          {/* Expand/Collapse Button */}
          <button
            onClick={() => setIsCardExpanded(!isCardExpanded)}
            className="p-2 hover:bg-gray-100 rounded-md transition-colors"
            aria-label={isCardExpanded ? '收起卡片' : '展开卡片'}
            aria-expanded={isCardExpanded}
          >
            <svg
              className={`w-5 h-5 text-gray-500 transition-transform duration-200 ${isCardExpanded ? 'rotate-180' : ''}`}
              fill="none"
              stroke="currentColor"
              viewBox="0 0 24 24"
            >
              <path
                strokeLinecap="round"
                strokeLinejoin="round"
                strokeWidth={2}
                d="M19 9l-7 7-7-7"
              />
            </svg>
          </button>

          {/* Close Button */}
          {onClose && (
            <button
              onClick={onClose}
              className="p-2 hover:bg-gray-100 rounded-md transition-colors"
              aria-label="关闭卡片"
            >
              <svg
                className="w-5 h-5 text-gray-500"
                fill="none"
                stroke="currentColor"
                viewBox="0 0 24 24"
              >
                <path
                  strokeLinecap="round"
                  strokeLinejoin="round"
                  strokeWidth={2}
                  d="M6 18L18 6M6 6l12 12"
                />
              </svg>
            </button>
          )}
        </div>
      </div>

      {/* Card Content */}
      {isCardExpanded && (
        <div className="px-6 py-4 space-y-4">
          {/* Thinking Display */}
          {thinkingMessages.length > 0 && isThinkingVisible && (
            <ThinkingDisplay
              thinkingMessages={thinkingMessages}
              isOpen={isThinkingVisible}
              onClose={() => setIsThinkingVisible(false)}
              onThinkingComplete={onThinkingComplete}
              isThinkingComplete={isCompleted}
            />
          )}

          {/* Audit Result Card */}
          {hasResult && (isCompleted || isResultVisible) && (
            <AuditResultCard
              auditPoint={auditPoint}
              rules={rules}
            />
          )}

          {/* Loading State for Rules */}
          {!hasResult && (status === 'thinking' || status === 'processing') && (
            <div className="flex items-center justify-center py-8 text-gray-500">
              <div className="flex items-center gap-2">
                <div className="w-5 h-5 border-2 border-blue-500 border-t-transparent rounded-full animate-spin" />
                <span className="text-sm">正在生成审核结果...</span>
              </div>
            </div>
          )}

          {/* Empty State */}
          {!hasResult && !isThinkingVisible && status === 'pending' && (
            <div className="text-center py-8 text-gray-500">
              <p className="text-sm">等待开始审核...</p>
            </div>
          )}
        </div>
      )}

      {/* Card Footer */}
      {isCompleted && hasResult && (
        <div className="px-6 py-3 bg-green-50 border-t border-green-200">
          <div className="flex items-center text-sm text-green-700">
            <span>✓</span>
            <span className="font-medium ml-2">审核完成</span>
            <span className="text-gray-500 ml-2">
              ({rules?.length ?? 0} 条规则)
            </span>
          </div>
        </div>
      )}
    </div>
  )
}
