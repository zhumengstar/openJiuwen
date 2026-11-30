/**
 * StreamingAuditCards Component
 *
 * Container component that vertically stacks multiple streaming audit cards.
 *
 * Features:
 * - Reserved interface for four card expansion
 * - Vertical stack layout
 * - Integrated with use-streaming-audit Hook
 */

'use client'

import { StreamingAuditCard, StreamingStatus } from './streaming-audit-card'
import type { RuleResult } from '@/types/credit-approval'

/**
 * Configuration for a single audit card
 */
export interface AuditCardConfig {
  id: string
  title: string
  auditPoint: string
  thinkingMessages: string[]
  rules?: RuleResult[]
  status: StreamingStatus
}

interface StreamingAuditCardsProps {
  cards: AuditCardConfig[]
  onThinkingComplete?: (cardId: string) => void
  onCardClose?: (cardId: string) => void
  className?: string
}

/**
 * StreamingAuditCards Component
 *
 * Displays multiple streaming audit cards in a vertical stack.
 * Designed to support up to 4 cards for the demo scenario.
 */
export function StreamingAuditCards({
  cards,
  onThinkingComplete,
  onCardClose,
  className = ''
}: StreamingAuditCardsProps) {
  return (
    <div className={`space-y-4 ${className}`}>
      {cards.map((card) => (
        <StreamingAuditCard
          key={card.id}
          title={card.title}
          auditPoint={card.auditPoint}
          thinkingMessages={card.thinkingMessages}
          rules={card.rules}
          status={card.status}
          onThinkingComplete={() => onThinkingComplete?.(card.id)}
          onClose={() => onCardClose?.(card.id)}
        />
      ))}

      {/* Empty State */}
      {cards.length === 0 && (
        <div className="text-center py-12 bg-white border border-gray-200 rounded-lg">
          <div className="text-gray-500">
            <svg
              className="w-16 h-16 mx-auto mb-4 text-gray-400"
              fill="none"
              stroke="currentColor"
              viewBox="0 0 24 24"
            >
              <path
                strokeLinecap="round"
                strokeLinejoin="round"
                strokeWidth={1.5}
                d="M9 12h6m-6 4h6m2 5H7a2 2 0 01-2-2V5a2 2 0 012-2h5.586a1 1 0 01.707.293l5.414 5.414a1 1 0 01.293.707V19a2 2 0 01-2 2z"
              />
            </svg>
            <p className="text-lg font-medium mb-2">暂无审核任务</p>
            <p className="text-sm">审核卡片将在此处显示</p>
          </div>
        </div>
      )}
    </div>
  )
}

/**
 * Props for the hook-integrated version
 */
interface UseStreamingAuditCardsProps {
  useStreamingAudit: {
    status: string
    thinkingMessages: string[]
    auditResult: import('@/lib/api/workflow/workflow-types').AuditPointResult | null
    error: string | null
    showThinking: boolean
    toggleThinking: () => void
  }
  maxCards?: number
  className?: string
  /** 自定义标题，如果不提供则使用 auditResult.audit_point */
  title?: string
}

/**
 * StreamingAuditCardsWithHook Component
 *
 * Version that integrates with use-streaming-audit Hook.
 * Displays streaming audit cards with real-time updates.
 */
export function StreamingAuditCardsWithHook({
  useStreamingAudit,
  maxCards = 1,
  className = '',
  title: customTitle
}: UseStreamingAuditCardsProps) {
  const { status, thinkingMessages, auditResult, error, showThinking, toggleThinking } = useStreamingAudit

  // Map status to StreamingStatus
  const getStreamingStatus = (): StreamingStatus => {
    if (error) return 'error'
    if (auditResult) return 'completed'
    if (status === 'streaming') return 'thinking'
    return 'pending'
  }

  // Get title from customTitle or auditResult
  const getCardTitle = () => {
    if (customTitle) return customTitle
    if (auditResult?.audit_point) return auditResult.audit_point
    return '借款人主体资格核实' // 默认标题
  }

  // Build cards array from audit result
  // Convert AuditRuleResult[] to RuleResult[] (same structure, different types)
  const cardTitle = getCardTitle()
  const cards: AuditCardConfig[] = auditResult ? [{
    id: 'borrower-qualification',
    title: cardTitle,
    auditPoint: auditResult.audit_point,
    thinkingMessages: thinkingMessages,
    rules: auditResult.rules as RuleResult[],
    status: getStreamingStatus()
  }] : (status !== 'idle' ? [{
    id: 'borrower-qualification',
    title: cardTitle,
    auditPoint: cardTitle,
    thinkingMessages: thinkingMessages,
    rules: undefined,
    status: getStreamingStatus()
  }] : [])

  // Handle thinking complete
  const handleThinkingComplete = () => {
    // console.log('Thinking complete')
  }

  // Display up to maxCards
  const displayCards = cards.slice(0, maxCards)

  // Don't render anything if idle and no cards
  if (status === 'idle' && cards.length === 0) {
    return null
  }

  return (
    <div className={`space-y-4 ${className}`}>
      {/* Header - 已隐藏 */}
      {/* <div className="flex items-center justify-between">
        <h2 className="text-lg font-semibold text-gray-900 flex items-center gap-2">
          🤖 AI智能审核（流式）
          {status === 'streaming' && (
            <span className="inline-flex items-center px-2 py-0.5 rounded text-xs font-medium bg-blue-100 text-blue-800">
              进行中
            </span>
          )}
          {auditResult && (
            <span className="inline-flex items-center px-2 py-0.5 rounded text-xs font-medium bg-green-100 text-green-800">
              已完成
            </span>
          )}
          {error && (
            <span className="inline-flex items-center px-2 py-0.5 rounded text-xs font-medium bg-red-100 text-red-800">
              错误
            </span>
          )}
        </h2>
      </div> */}

      {/* Cards */}
      {displayCards.map((card) => (
        <StreamingAuditCard
          key={card.id}
          title={card.title}
          auditPoint={card.auditPoint}
          thinkingMessages={card.thinkingMessages}
          rules={card.rules}
          status={card.status}
          initialExpanded={showThinking}
          onThinkingComplete={handleThinkingComplete}
        />
      ))}

      {/* Empty State */}
      {status !== 'idle' && displayCards.length === 0 && (
        <div className="text-center py-12 bg-white border border-gray-200 rounded-lg">
          <div className="text-gray-500">
            <svg
              className="w-16 h-16 mx-auto mb-4 text-gray-400"
              fill="none"
              stroke="currentColor"
              viewBox="0 0 24 24"
            >
              <path
                strokeLinecap="round"
                strokeLinejoin="round"
                strokeWidth={1.5}
                d="M9 12h6m-6 4h6m2 5H7a2 2 0 01-2-2V5a2 2 0 012-2h5.586a1 1 0 01.707.293l5.414 5.414a1 1 0 01.293.707V19a2 2 0 01-2 2z"
              />
            </svg>
            <p className="text-lg font-medium mb-2">等待审核数据...</p>
          </div>
        </div>
      )}
    </div>
  )
}
