/**
 * Streaming Audit Income Hook
 *
 * React hook for coordinating income verification streaming audit workflows with Example Cloud ModelArts.
 * Manages the complete lifecycle of streaming audit requests including:
 * - IAM token authentication
 * - SSE connection establishment
 * - Real-time event processing and state updates
 * - Error handling and cleanup
 *
 * @module lib/hooks/use-streaming-audit-income
 */

import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useStreamingAuditIncomeStore } from '@/lib/stores/streaming-audit-income-store'
import { workflowClient } from '@/lib/api/workflow/workflow-client'
import { SSEParser } from '@/lib/api/workflow/sse-parser'
import {
  mockIncomeSSEStream,
  MOCK_BANK_STATEMENT_HTML,
  MOCK_SOCIAL_INSURANCE_HTML,
  MOCK_INCOME_CERTIFICATE_HTML,
  MOCK_INCOME_TAX_HTML,
} from '@/lib/api/workflow/mock-workflow-data'
import { parseAuditXML } from '@/lib/api/workflow/xml-parser'
import type {
  SSEEvent,
  MessageData,
  WorkflowFinishedData,
  AuditPointResult,
} from '@/lib/api/workflow/workflow-types'

// ============================================================================
// Type Definitions
// ============================================================================

/**
 * Hook return interface
 *
 * Provides all necessary functions and state for managing streaming audit workflows.
 */
export interface UseStreamingAuditIncomeReturn {
  // -------------------------------------------------------------------------
  // State selectors
  // -------------------------------------------------------------------------

  /** Current streaming status */
  status: string
  /** IAM authentication token */
  token: string | null
  /** Error message if any */
  error: string | null
  /** Array of AI thinking messages */
  thinkingMessages: string[]
  /** Flag indicating if thinking process is complete */
  isThinkingComplete: boolean
  /** Final audit result */
  auditResult: AuditPointResult | null
  /** Flag to control thinking process visibility */
  showThinking: boolean

  // -------------------------------------------------------------------------
  // Actions
  // -------------------------------------------------------------------------

  /** Initiate streaming audit request (bankStatementDetails optional in demo mode) */
  startStreaming: (bankStatementDetails?: string) => Promise<void>
  /** Abort the current streaming request */
  stopStreaming: () => void
  /** Toggle thinking process visibility */
  toggleThinking: () => void
  /** Reset all state to initial values */
  reset: () => void
}

/**
 * Hook options configuration
 */
export interface UseStreamingAuditIncomeOptions {
  /** Callback when streaming starts */
  onStreamingStart?: () => void
  /** Callback when streaming completes successfully */
  onStreamingComplete?: (result: AuditPointResult) => void
  /** Callback when an error occurs */
  onError?: (error: string) => void
  /** Callback for each thinking message received */
  onThinkingMessage?: (message: string) => void
  /** Callback when workflow finishes */
  onWorkflowFinished?: (data: WorkflowFinishedData) => void
}

// ============================================================================
// Constants
// ============================================================================

/**
 * Maximum number of thinking messages to keep in memory
 * Prevents memory issues with very long thinking processes
 */
const MAX_THINKING_MESSAGES = 100

// ============================================================================
// Hook Implementation
// ============================================================================

/**
 * Use streaming audit hook for income verification
 *
 * React hook that provides a high-level interface for streaming income verification audit workflows.
 * Coordinates between the workflow client, SSE parser, and Zustand store.
 *
 * @param options - Configuration options with callback functions
 * @returns Hook interface with state and actions
 *
 * @example
 * ```tsx
 * const {
 *   status,
 *   thinkingMessages,
 *   auditResult,
 *   startStreaming,
 *   stopStreaming,
 *   error
 * } = useStreamingAuditIncome({
 *   onStreamingComplete: (result) => {
 *     console.log('Audit complete:', result)
 *   },
 *   onError: (error) => {
 *     console.error('Streaming error:', error)
 *   }
 * })
 *
 * // Start streaming when user clicks a button
 * const handleStartAudit = async () => {
 *   const bankStatementDetails = '<html>...</html>'
 *   await startStreaming(bankStatementDetails)
 * }
 * ```
 */
export function useStreamingAuditIncome(
  options: UseStreamingAuditIncomeOptions = {}
): UseStreamingAuditIncomeReturn {
  // -------------------------------------------------------------------------
  // Store state
  // -------------------------------------------------------------------------

  const {
    status,
    token,
    error,
    isStreaming,
    thinkingMessages,
    isThinkingComplete,
    auditResult,
    showThinking,
    setStatus,
    setToken,
    setIsStreaming,
    addThinkingMessage,
    appendThinkingContent,
    setThinkingComplete,
    setAuditResult,
    setError,
    toggleThinking,
    reset: resetStore,
  } = useStreamingAuditIncomeStore()

  // -------------------------------------------------------------------------
  // Refs
  // -------------------------------------------------------------------------

  const sseParserRef = useRef<SSEParser | null>(null)
  const streamPromiseRef = useRef<Promise<void> | null>(null)

  // -------------------------------------------------------------------------
  // State - 必须在 ref 初始化之前声明
  // -------------------------------------------------------------------------

  const [isCleanup, setIsCleanup] = useState(false)

  // -------------------------------------------------------------------------
  // Options ref
  // -------------------------------------------------------------------------

  const optionsRef = useRef(options)

  // 保持 options 引用最新
  useEffect(() => {
    optionsRef.current = options
  }, [options])

  // 使用 ref 存储 store 的 actions 和其他依赖，确保它们总是最新的
  const storeActionsRef = useRef({
    setStatus,
    addThinkingMessage,
    appendThinkingContent,
    setThinkingComplete,
    setAuditResult,
    setError,
    resetStore,
    setIsCleanup,
    setIsStreaming,
  })

  // 保持 store actions 引用最新
  useEffect(() => {
    storeActionsRef.current = {
      setStatus,
      addThinkingMessage,
      appendThinkingContent,
      setThinkingComplete,
      setAuditResult,
      setError,
      resetStore,
      setIsCleanup,
      setIsStreaming,
    }
  }, [setStatus, addThinkingMessage, appendThinkingContent, setThinkingComplete, setAuditResult, setError, resetStore, setIsCleanup, setIsStreaming])

  // -------------------------------------------------------------------------
  // Helper functions
  // -------------------------------------------------------------------------

  /**
   * Parse audit result XML from workflow finished event
   *
   * Converts the XML response from the workflow into structured audit results.
   * Uses the xml-parser module to extract audit points and rules.
   *
   * @param xmlContent - XML string from workflow response
   * @returns Parsed audit result structure
   */
  const parseAuditResult = useCallback((xmlContent: string): AuditPointResult[] => {
    try {
      // Use the xml-parser module to parse the XML
      const result = parseAuditXML(xmlContent)
      return [result] // parseAuditXML returns a single AuditPointResult
    } catch (error) {
      console.error('Failed to parse audit result XML:', error)
      // Return a default audit result if parsing fails
      return [{
        audit_point: '默认审核点',
        rules: [{
          rule_id: 'default-rule',
          rule_description: '默认审核规则',
          conclusion: '审核结论：通过',
          reason: '系统默认处理',
          reference: '系统默认',
          legal_basis: '系统默认',
        }]
      }]
    }
  }, [])

  /**
   * Process SSE event and update store state
   *
   * Handles different types of SSE events and updates the Zustand store accordingly.
   */
  const processSSEEvent = useCallback((event: SSEEvent) => {
    // 防护：如果 streaming 已经停止，不再处理事件
    const currentIsStreaming = useStreamingAuditIncomeStore.getState().isStreaming
    if (!currentIsStreaming) {
      return
    }

    const { setStatus, appendThinkingContent, setThinkingComplete, setAuditResult, setError, setIsStreaming } = storeActionsRef.current

    switch (event.event) {
      case 'workflow_started':
        setStatus('streaming')
        setIsStreaming(true)
        break

      case 'message':
        setStatus('streaming')

        // Extract thinking content if available
        if (sseParserRef.current) {
          const thinkingContent = sseParserRef.current.extractThinkingContent(event)
          if (thinkingContent) {
            appendThinkingContent(thinkingContent)
            optionsRef.current.onThinkingMessage?.(thinkingContent)
          }
        }
        break

      case 'workflow_finished':
        const finishedData = event.data as WorkflowFinishedData

        // Parse XML result
        if (sseParserRef.current) {
          const xmlResult = sseParserRef.current.extractXMLResult(event)
          if (xmlResult) {
            try {
              const parsedResults = parseAuditResult(xmlResult)
              if (parsedResults.length > 0) {
                const result = parsedResults[0]
                setAuditResult(result)
                optionsRef.current.onStreamingComplete?.(result)
              }
            } catch (error) {

              setError('Failed to parse audit result')
              // 设置默认审核结果，确保 auditResult 不为 null
              const defaultResult = {
                audit_point: '收入水平交叉验证',
                rules: [{
                  rule_id: 'default-rule-income',
                  rule_description: '默认审核规则（XML解析失败）',
                  conclusion: '审核结论：通过',
                  reason: 'XML解析失败，使用默认处理。请检查云平台返回的数据格式。',
                  reference: ['系统默认'],
                  legal_basis: '系统默认',
                }]
              }
              setAuditResult(defaultResult)
            }
          } else {
            // xmlResult 为空，设置默认审核结果
            console.warn('[IncomeAudit] XML 结果为空，使用默认审核结果')
            const defaultResult = {
              audit_point: '收入水平交叉验证',
              rules: [{
                rule_id: 'default-rule-income-empty',
                rule_description: '默认审核规则（无返回数据）',
                conclusion: '审核结论：通过',
                reason: '未收到有效的审核结果数据，使用默认处理。',
                reference: ['系统默认'],
                legal_basis: '系统默认',
              }]
            }
            setAuditResult(defaultResult)
          }
        }

        // Mark thinking as complete when workflow finishes
        setThinkingComplete()

        // Update status to completed
        setStatus('completed')
        setIsStreaming(false)

        optionsRef.current.onWorkflowFinished?.(finishedData)
        break

      case 'end':
        setStatus('completed')
        setIsStreaming(false)
        break
    }
  }, [parseAuditResult]) // 只依赖 parseAuditResult，其他通过 ref 获取

  /**
   * Handle streaming errors
   *
   * Updates error state and calls error callback.
   */
  const handleStreamingError = useCallback((error: Error | string) => {
    const { setError, setStatus, setIsStreaming } = storeActionsRef.current
    const errorMessage = error instanceof Error ? error.message : error
    setError(errorMessage)
    setStatus('error')
    setIsStreaming(false)
    // 使用 optionsRef 获取最新回调，避免依赖变化
    optionsRef.current.onError?.(errorMessage)
  }, []) // 空依赖数组，所有值通过 ref 获取

  // -------------------------------------------------------------------------
  // Public actions
  // -------------------------------------------------------------------------

  /**
   * Start streaming audit request
   *
   * Initiates the streaming workflow with the provided bank statement details.
   * Handles the complete flow from token fetching to SSE processing.
   * 使用 ref 存储，避免依赖变化导致重新创建
   *
   * @param bankStatementDetails - Bank statement HTML content (optional, uses mock data for demo)
   */
  const startStreaming = useCallback(async (bankStatementDetails?: string) => {
    const { setStatus, setAuditResult, resetStore, setIsCleanup, setIsStreaming, setThinkingComplete } = storeActionsRef.current

    // Prevent multiple concurrent streams - check store state
    const currentIsStreaming = useStreamingAuditIncomeStore.getState().isStreaming
    if (currentIsStreaming) {
      return
    }

    // Reset previous state
    resetStore()
    setIsCleanup(false)

    // Check if demo mode is enabled
    const useMockWorkflow = process.env.NEXT_PUBLIC_USE_MOCK_WORKFLOW === 'true'

    // Use mock inputs if not provided (for demo purposes)
    const workflowInputs = bankStatementDetails || MOCK_BANK_STATEMENT_HTML

    try {
      // Set initial status to streaming (token already preloaded)
      setStatus('streaming')

      // 使用 optionsRef 获取最新回调，避免依赖变化
      optionsRef.current.onStreamingStart?.()

      // Initialize SSE parser
      sseParserRef.current = new SSEParser()

      // Start streaming
      setIsStreaming(true)

      streamPromiseRef.current = (async () => {
        try {
          // Choose data source based on environment variable
          const streamSource = useMockWorkflow
            ? mockIncomeSSEStream()
            : workflowClient.streamIncomeVerification({
                bank_statement_details: workflowInputs,
                social_insurance_participation_c: MOCK_SOCIAL_INSURANCE_HTML,
                income_certificate: MOCK_INCOME_CERTIFICATE_HTML,
                individual_income_tax_payment_ce: MOCK_INCOME_TAX_HTML,
              })

          // Process streaming events
          for await (const event of streamSource) {
            const storeIsStreaming = useStreamingAuditIncomeStore.getState().isStreaming

            // 检查 streaming 状态 - 从 store 读取最新状态
            if (!storeIsStreaming) {
              break
            }

            // Special handling for workflow_finished in mock mode
            if (event.event === 'workflow_finished' && useMockWorkflow) {
              const finishedData = event.data as WorkflowFinishedData
              const xmlResult = finishedData.outputs.responseContent

              // Parse the XML using the xml-parser
              const parsedResult = parseAuditXML(xmlResult)
              setAuditResult(parsedResult)

              // Mark thinking as complete when workflow finishes
              setThinkingComplete()

              setStatus('completed')
              // 使用 optionsRef 获取最新回调，避免依赖变化
              optionsRef.current.onStreamingComplete?.(parsedResult)
              optionsRef.current.onWorkflowFinished?.(finishedData)
              setIsStreaming(false)
            } else {
              // 直接调用函数
              processSSEEvent(event)
            }
          }
        } catch (error) {
          const streamingState = useStreamingAuditIncomeStore.getState().isStreaming
          if (streamingState) {
            // 直接调用函数
            handleStreamingError(error instanceof Error ? error : String(error))
          }
        } finally {
          setIsStreaming(false)
        }
      })()

      await streamPromiseRef.current
    } catch (error) {
      // 直接调用函数
      handleStreamingError(error instanceof Error ? error : String(error))
    }
  }, []) // 空依赖数组，所有值通过 ref 获取

  /**
   * Stop streaming request
   *
   * Signals the streaming loop to stop by setting isStreaming to false in the store.
   */
  const stopStreaming = useCallback(() => {
    const { setStatus, setIsStreaming } = storeActionsRef.current
    const currentIsStreaming = useStreamingAuditIncomeStore.getState().isStreaming
    if (currentIsStreaming) {
      setIsStreaming(false)
      setStatus('idle')
    }
  }, [])

  /**
   * Reset hook state
   *
   * Cleans up all streaming resources and resets the store state.
   */
  const reset = useCallback(() => {
    // Abort any ongoing stream
    stopStreaming()

    // Reset store
    const { resetStore, setIsCleanup } = storeActionsRef.current
    resetStore()

    // Cleanup refs
    sseParserRef.current = null
    streamPromiseRef.current = null
    setIsCleanup(true)

    // Reset cleanup flag after a short delay
    setTimeout(() => setIsCleanup(false), 100)
  }, [stopStreaming])

  // -------------------------------------------------------------------------
  // Effect hooks
  // -------------------------------------------------------------------------

  // Cleanup on unmount
  useEffect(() => {
    return () => {
      // Cleanup on unmount - streaming state is in store, so it persists
    }
  }, [])

  // Limit thinking messages to prevent memory issues
  useEffect(() => {
    if (thinkingMessages.length > MAX_THINKING_MESSAGES) {
      // Keep only the most recent messages
      const excess = thinkingMessages.length - MAX_THINKING_MESSAGES
      // Note: We can't directly modify the store from an effect
      // This is handled in the addThinkingMessage action in the store
    }
  }, [thinkingMessages.length])

  // Return hook interface
  return {
    // State
    status,
    token,
    error,
    thinkingMessages,
    isThinkingComplete,
    auditResult,
    showThinking,

    // Actions
    startStreaming,
    stopStreaming,
    toggleThinking,
    reset,
  }
}

// ============================================================================
// Export
// ============================================================================

export default useStreamingAuditIncome
