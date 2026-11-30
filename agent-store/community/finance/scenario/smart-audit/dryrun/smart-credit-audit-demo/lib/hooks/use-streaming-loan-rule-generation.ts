/**
 * Streaming Loan Rule Generation Hook
 *
 * React hook for coordinating loan rule generation streaming workflows with Example Cloud ModelArts.
 * Manages the complete lifecycle of streaming requests including:
 * - IAM token authentication
 * - SSE connection establishment
 * - Real-time event processing and state updates
 * - Error handling and cleanup
 *
 * @module lib/hooks/use-streaming-loan-rule-generation
 */

import { useCallback, useEffect, useRef, useState } from 'react'
import { workflowClient } from '@/lib/api/workflow/workflow-client'
import { SSEParser } from '@/lib/api/workflow/sse-parser'
import {
  mockLoanRuleSSEStream,
  MOCK_LOAN_MANAGEMENT_HTML,
} from '@/lib/api/workflow/loan-rule-workflow-config'
import type {
  SSEEvent,
  MessageData,
  WorkflowFinishedData,
} from '@/lib/api/workflow/workflow-types'

// ============================================================================
// Type Definitions
// ============================================================================

/**
 * 结构化审核规则数据
 * Structured audit rule data from API response
 */
export interface LoanRuleResult {
  "审核规则与要点": Array<{
    "审核要点": string
    "审核规则": string[]
    "所需凭证": string[]
    "引用法规": string
  }>
}

/**
 * Hook return interface
 *
 * Provides all necessary functions and state for managing streaming loan rule generation.
 */
export interface UseStreamingLoanRuleGenerationReturn {
  // -------------------------------------------------------------------------
  // State selectors
  // -------------------------------------------------------------------------

  /** Current streaming status */
  status: 'idle' | 'fetching_token' | 'streaming' | 'completed' | 'error'
  /** Error message if any */
  error: string | null
  /** Array of thinking messages (preserving newlines) */
  thinkingMessages: string[]
  /** Flag indicating if thinking process is complete */
  isThinkingComplete: boolean
  /** Final structured result */
  ruleResult: LoanRuleResult | null
  /** Flag to control thinking process visibility */
  showThinking: boolean

  // -------------------------------------------------------------------------
  // Actions
  // -------------------------------------------------------------------------

  /** Initiate streaming request */
  startStreaming: () => Promise<void>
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
export interface UseStreamingLoanRuleGenerationOptions {
  /** Callback when streaming starts */
  onStreamingStart?: () => void
  /** Callback when streaming completes successfully */
  onStreamingComplete?: (result: LoanRuleResult) => void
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
 */
const MAX_THINKING_MESSAGES = 500

// ============================================================================
// Hook Implementation
// ============================================================================

/**
 * Use streaming loan rule generation hook
 *
 * React hook that provides a high-level interface for streaming loan rule generation.
 *
 * @param options - Configuration options with callback functions
 * @returns Hook interface with state and actions
 */
export function useStreamingLoanRuleGeneration(
  options: UseStreamingLoanRuleGenerationOptions = {}
): UseStreamingLoanRuleGenerationReturn {
  // -------------------------------------------------------------------------
  // State
  // -------------------------------------------------------------------------

  const [status, setStatus] = useState<'idle' | 'fetching_token' | 'streaming' | 'completed' | 'error'>('idle')
  const [error, setError] = useState<string | null>(null)
  const [thinkingMessages, setThinkingMessages] = useState<string[]>([])
  const [isThinkingComplete, setIsThinkingComplete] = useState(false)
  const [ruleResult, setRuleResult] = useState<LoanRuleResult | null>(null)
  const [showThinking, setShowThinking] = useState(true)

  // -------------------------------------------------------------------------
  // Refs
  // -------------------------------------------------------------------------

  const abortControllerRef = useRef<AbortController | null>(null)
  const sseParserRef = useRef<SSEParser | null>(null)
  const isStreamingRef = useRef(false)
  const streamPromiseRef = useRef<Promise<void> | null>(null)

  // Options ref
  const optionsRef = useRef(options)

  // Keep options ref up to date
  useEffect(() => {
    optionsRef.current = options
  }, [options])

  // -------------------------------------------------------------------------
  // Helper functions
  // -------------------------------------------------------------------------

  /**
   * Parse structured result from workflow finished event
   * The result is a JSON string containing审核规则与要点
   */
  const parseStructuredResult = useCallback((jsonString: string): LoanRuleResult => {
    try {
      // Remove markdown code block markers if present
      let cleanedJson = jsonString
        .replace(/^```json\s*/i, '')  // Remove ```json at start
        .replace(/^```\s*/i, '')     // Remove ``` at start
        .replace(/```\s*$/i, '')     // Remove ``` at end
        .trim()                        // Trim whitespace

      console.log('[parseStructuredResult] 原始数据长度:', jsonString.length)
      console.log('[parseStructuredResult] 清理后长度:', cleanedJson.length)
      console.log('[parseStructuredResult] 清理后数据(前500字符):', cleanedJson.substring(0, 500))

      const result = JSON.parse(cleanedJson) as LoanRuleResult
      console.log('[parseStructuredResult] 解析成功，审核要点数量:', result["审核规则与要点"]?.length)
      return result
    } catch (error) {

      return { "审核规则与要点": [] }
    }
  }, [])

  /**
   * Process SSE event and update state
   */
  const processSSEEvent = useCallback((event: SSEEvent) => {
    // Don't process if streaming has stopped
    if (!isStreamingRef.current) {
      return
    }

    switch (event.event) {
      case 'workflow_started':
        setStatus('streaming')
        break

      case 'message':
        const messageData = event.data as MessageData

        // Extract thinking content if available
        if (sseParserRef.current) {
          const thinkingContent = sseParserRef.current.extractThinkingContent(event)
          if (thinkingContent) {
            // Append new content to the last message if it's a continuation
            // Otherwise add as new message
            setThinkingMessages(prev => {
              if (prev.length > 0 && !prev[prev.length - 1].endsWith('\n') && !thinkingContent.startsWith('\n')) {
                // Continue the last message
                return [...prev.slice(0, -1), prev[prev.length - 1] + thinkingContent]
              } else {
                // Add new message
                return [...prev, thinkingContent]
              }
            })
            // Limit messages to prevent memory issues
            if (thinkingMessages.length >= MAX_THINKING_MESSAGES) {
              setThinkingMessages(prev => prev.slice(-MAX_THINKING_MESSAGES / 2))
            }
            optionsRef.current.onThinkingMessage?.(thinkingContent)
          }
        }
        break

      case 'workflow_finished':
        const finishedData = event.data as WorkflowFinishedData

        // Parse structured JSON result
        if (sseParserRef.current) {
          const xmlResult = sseParserRef.current.extractXMLResult(event)
          if (xmlResult) {
            try {
              const result = parseStructuredResult(xmlResult)
              setRuleResult(result)
              optionsRef.current.onStreamingComplete?.(result)
            } catch (error) {
              console.error('Failed to parse structured result:', error)
              setError('Failed to parse structured result')
            }
          }
        }

        // Mark thinking as complete when workflow finishes
        setIsThinkingComplete(true)
        setStatus('completed')
        isStreamingRef.current = false
        optionsRef.current.onWorkflowFinished?.(finishedData)
        break

      case 'end':
        setStatus('completed')
        isStreamingRef.current = false
        break
    }
  }, [parseStructuredResult, thinkingMessages.length])

  /**
   * Handle streaming errors
   */
  const handleStreamingError = useCallback((error: Error | string) => {
    const errorMessage = error instanceof Error ? error.message : error
    setError(errorMessage)
    setStatus('error')
    isStreamingRef.current = false
    optionsRef.current.onError?.(errorMessage)
  }, [])

  // -------------------------------------------------------------------------
  // Public actions
  // -------------------------------------------------------------------------

  /**
   * Start streaming request
   */
  const startStreaming = useCallback(async () => {
    // Prevent multiple concurrent streams
    if (isStreamingRef.current) {
      console.warn('[useStreamingLoanRuleGeneration] Streaming already in progress')
      return
    }

    console.log('%c[useStreamingLoanRuleGeneration] ', 'color: #ff6600; font-weight: bold', '开始流式贷款规则生成')
    console.log('='.repeat(80))

    // Reset previous state
    setStatus('idle')
    setError(null)
    setThinkingMessages([])
    setIsThinkingComplete(false)
    setRuleResult(null)

    // Check if demo mode is enabled
    const useMockWorkflow = process.env.NEXT_PUBLIC_USE_MOCK_WORKFLOW === 'true'
    console.log('[useStreamingLoanRuleGeneration] NEXT_PUBLIC_USE_MOCK_WORKFLOW:', process.env.NEXT_PUBLIC_USE_MOCK_WORKFLOW)
    console.log('[useStreamingLoanRuleGeneration] 使用Mock数据:', useMockWorkflow)
    console.log('[useStreamingLoanRuleGeneration] MOCK_LOAN_MANAGEMENT_HTML:', MOCK_LOAN_MANAGEMENT_HTML)

    try {
      setStatus('fetching_token')
      optionsRef.current.onStreamingStart?.()

      // Initialize SSE parser
      sseParserRef.current = new SSEParser()

      // Start streaming
      isStreamingRef.current = true
      streamPromiseRef.current = (async () => {
        try {
          abortControllerRef.current = new AbortController()

          // Choose data source based on environment variable
          console.log('[useStreamingLoanRuleGeneration] 准备获取流式数据源...')
          const streamSource = useMockWorkflow
            ? mockLoanRuleSSEStream()
            : workflowClient.streamLoanRuleGeneration({
                loan_management: MOCK_LOAN_MANAGEMENT_HTML,
              })

          console.log('[useStreamingLoanRuleGeneration] 开始处理SSE事件流...')
          let eventCount = 0
          let messageCount = 0

          // Process streaming events
          for await (const event of streamSource) {
            eventCount++

            if (abortControllerRef.current?.signal.aborted) {
              console.log('[useStreamingLoanRuleGeneration] 请求被中止')
              break
            }

            // Track message events
            if (event.event === 'message') {
              messageCount++
            }

            // Special handling for workflow_finished in mock mode
            if (event.event === 'workflow_finished' && useMockWorkflow) {
              const finishedData = event.data as WorkflowFinishedData
              const jsonResult = finishedData.outputs.responseContent

              console.log('[useStreamingLoanRuleGeneration] Mock模式Workflow完成')
              const result = parseStructuredResult(jsonResult)
              console.log('[useStreamingLoanRuleGeneration] 解析结果:', result)
              setRuleResult(result)
              setIsThinkingComplete(true)
              setStatus('completed')
              optionsRef.current.onStreamingComplete?.(result)
              optionsRef.current.onWorkflowFinished?.(finishedData)
              isStreamingRef.current = false
            } else {
              processSSEEvent(event)
            }
          }

          console.log(`[useStreamingLoanRuleGeneration] 流式处理完成，共处理 ${eventCount} 个事件，其中 ${messageCount} 个消息事件`)
        } catch (error) {
          if (!abortControllerRef.current?.signal.aborted) {
            console.error('[useStreamingLoanRuleGeneration] 流式处理错误:', error)
            handleStreamingError(error instanceof Error ? error : String(error))
          }
        } finally {
          isStreamingRef.current = false
          abortControllerRef.current = null
        }
      })()

      await streamPromiseRef.current
    } catch (error) {
      console.error('[useStreamingLoanRuleGeneration] 启动流式请求失败:', error)
      handleStreamingError(error instanceof Error ? error : String(error))
    }
  }, [parseStructuredResult, processSSEEvent, handleStreamingError])

  /**
   * Stop streaming request
   */
  const stopStreaming = useCallback(() => {
    if (isStreamingRef.current && abortControllerRef.current) {
      abortControllerRef.current.abort()
      isStreamingRef.current = false
      setStatus('idle')
    }
  }, [])

  /**
   * Reset hook state
   */
  const reset = useCallback(() => {
    stopStreaming()
    setStatus('idle')
    setError(null)
    setThinkingMessages([])
    setIsThinkingComplete(false)
    setRuleResult(null)
    sseParserRef.current = null
    streamPromiseRef.current = null
  }, [stopStreaming])

  /**
   * Toggle thinking visibility
   */
  const toggleThinking = useCallback(() => {
    setShowThinking(prev => !prev)
  }, [])

  // -------------------------------------------------------------------------
  // Effect hooks
  // -------------------------------------------------------------------------

  // Cleanup on unmount
  useEffect(() => {
    return () => {
      if (isStreamingRef.current && abortControllerRef.current) {
        abortControllerRef.current.abort()
        isStreamingRef.current = false
      }
    }
  }, [])

  // -------------------------------------------------------------------------
  // Return hook interface
  // -------------------------------------------------------------------------
  return {
    status,
    error,
    thinkingMessages,
    isThinkingComplete,
    ruleResult,
    showThinking,
    startStreaming,
    stopStreaming,
    toggleThinking,
    reset,
  }
}

// ============================================================================
// Export
// ============================================================================

export default useStreamingLoanRuleGeneration
