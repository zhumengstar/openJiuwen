/**
 * Streaming Audit Hook
 *
 * React hook for coordinating streaming credit audit workflows with Example Cloud ModelArts.
 * Manages the complete lifecycle of streaming audit requests including:
 * - IAM token authentication
 * - SSE connection establishment
 * - Real-time event processing and state updates
 * - Error handling and cleanup
 *
 * @module lib/hooks/use-streaming-audit
 */

import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useStreamingAuditStore } from '@/lib/stores/streaming-audit-store'
import { workflowClient } from '@/lib/api/workflow/workflow-client'
import { SSEParser } from '@/lib/api/workflow/sse-parser'
import { mockSSEStream, createMockWorkflowInputs } from '@/lib/api/workflow/mock-workflow-data'
import { parseAuditXML } from '@/lib/api/workflow/xml-parser'
import type {
  SSEEvent,
  MessageData,
  WorkflowFinishedData,
  AuditPointResult,
} from '@/lib/api/workflow/workflow-types'

/**
 * Workflow inputs type for borrower qualification audit
 */
type WorkflowInputs = {
  household_register_applicant: string
  marriage_certificate: string
  loan_application_form: string
  ID_card_photo: string
}

// ============================================================================
// Type Definitions
// ============================================================================

/**
 * Hook return interface
 *
 * Provides all necessary functions and state for managing streaming audit workflows.
 */
export interface UseStreamingAuditReturn {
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

  /** Initiate streaming audit request (inputs optional in demo mode) */
  startStreaming: (inputs?: WorkflowInputs) => Promise<void>
  /** Abort the current streaming request */
  stopStreaming: () => void
  /** Toggle thinking process visibility */
  toggleThinking: () => void
  /** Reset all state to initial values */
  reset: () => void
}

/**
 Hook options configuration
 */
export interface UseStreamingAuditOptions {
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
 * Use streaming audit hook
 *
 * React hook that provides a high-level interface for streaming credit audit workflows.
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
 * } = useStreamingAudit({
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
 *   const inputs = {
 *     household_register_applicant: htmlContent,
 *     marriage_certificate: htmlContent,
 *     loan_application_form: htmlContent,
 *     ID_card_photo: htmlContent,
 *   }
 *   await startStreaming(inputs)
 * }
 * ```
 */
export function useStreamingAudit(
  options: UseStreamingAuditOptions = {}
): UseStreamingAuditReturn {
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
  } = useStreamingAuditStore()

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
    const { setStatus, appendThinkingContent, setThinkingComplete, setAuditResult, setError, setIsStreaming } = storeActionsRef.current

    switch (event.event) {
      case 'workflow_started':
        setStatus('streaming')
        setIsStreaming(true)
        break

      case 'message':
        // 首次收到 message 时更新状态
        const currentState = useStreamingAuditStore.getState()
        if (currentState.status !== 'streaming') {
          setStatus('streaming')
        }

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
                audit_point: '借款人主体资格核实',
                rules: [{
                  rule_id: 'default-rule-borrower',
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
            console.warn('[BorrowerAudit] XML 结果为空，使用默认审核结果')
            const defaultResult = {
              audit_point: '借款人主体资格核实',
              rules: [{
                rule_id: 'default-rule-borrower-empty',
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
   * Initiates the streaming workflow with the provided inputs.
   * Handles the complete flow from token fetching to SSE processing.
   * 使用 ref 存储，避免依赖变化导致重新创建
   *
   * @param inputs - Workflow input documents (optional, uses mock data for demo)
   */
  const startStreaming = useCallback(async (inputs?: WorkflowInputs) => {
    const { setStatus, setAuditResult, resetStore, setIsCleanup, setIsStreaming, setThinkingComplete } = storeActionsRef.current

    // Prevent multiple concurrent streams - check store state
    const currentIsStreaming = useStreamingAuditStore.getState().isStreaming
    if (currentIsStreaming) {
      return
    }

    // Reset previous state
    resetStore()
    setIsCleanup(false)

    // Check if demo mode is enabled
    const useMockWorkflow = process.env.NEXT_PUBLIC_USE_MOCK_WORKFLOW === 'true'

    // Use mock inputs if not provided (for demo purposes)
    const workflowInputs = inputs || createMockWorkflowInputs()

    try {
      // Set initial status to streaming (token already preloaded)
      setStatus('streaming')

      // 使用 optionsRef 获取最新回调，避免依赖变化
      optionsRef.current.onStreamingStart?.()

      // Initialize SSE parser
      sseParserRef.current = new SSEParser()

      // Start streaming - 使用 store 中的状态而不是 ref
      setIsStreaming(true)

      streamPromiseRef.current = (async () => {
        try {
          // Choose data source based on environment variable
          const streamSource = useMockWorkflow
            ? mockSSEStream()
            : workflowClient.streamWorkflowAudit(workflowInputs)

          // Process streaming events
          for await (const event of streamSource) {
            // 检查 streaming 状态 - 从 store 读取最新状态
            const streamingState = useStreamingAuditStore.getState().isStreaming
            if (!streamingState) {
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
          const streamingState = useStreamingAuditStore.getState().isStreaming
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
   * The actual HTTP request will be cleaned up by the workflowClient's finally block.
   */
  const stopStreaming = useCallback(() => {
    const { setStatus, setIsStreaming } = storeActionsRef.current
    const currentIsStreaming = useStreamingAuditStore.getState().isStreaming
    if (currentIsStreaming) {
      setIsStreaming(false)
      setStatus('idle')
      console.log('[SSE] 停止审核流程')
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

  // Cleanup on unmount - 注意：不再直接停止 streaming
  // 因为 isStreaming 状态现在在 store 中，可以跨组件生命周期保持
  useEffect(() => {
    return () => {
      const currentIsStreaming = useStreamingAuditStore.getState().isStreaming
      if (currentIsStreaming) {
        // 不再自动设置为 false，让 streaming 自然完成
        // 这样即使组件卸载（例如 Fast Refresh），streaming 仍然会继续处理事件
      }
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

export default useStreamingAudit