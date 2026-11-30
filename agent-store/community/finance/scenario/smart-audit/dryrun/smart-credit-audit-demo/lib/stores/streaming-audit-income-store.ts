/**
 * Streaming Audit Income Store
 *
 * Zustand state management for income verification streaming audit functionality.
 * Independent store for income level cross-verification workflow.
 *
 * @module lib/stores/streaming-audit-income-store
 */

import { create } from 'zustand'
import { devtools } from 'zustand/middleware'
import type {
  StreamingAuditStatus,
  AuditPointResult,
} from '@/lib/api/workflow/workflow-types'

// ============================================================================
// Type Definitions
// ============================================================================

/**
 * Streaming audit state interface
 *
 * Manages the complete state for workflow-driven streaming audit.
 * Extends the base state with actions for state mutations.
 */
export interface StreamingAuditState {
  // -------------------------------------------------------------------------
  // Status fields
  // -------------------------------------------------------------------------

  /** Current streaming status */
  status: StreamingAuditStatus
  /** Current IAM authentication token (null if not fetched) */
  token: string | null
  /** Error message if status is 'error' */
  error: string | null

  // -------------------------------------------------------------------------
  // Streaming control fields
  // -------------------------------------------------------------------------

  /** Flag indicating if streaming is currently active (persists across component remounts) */
  isStreaming: boolean

  // -------------------------------------------------------------------------
  // Thinking process fields
  // -------------------------------------------------------------------------

  /** Array of thinking messages from AI reasoning process */
  thinkingMessages: string[]
  /** Flag indicating if thinking process is complete */
  isThinkingComplete: boolean

  // -------------------------------------------------------------------------
  // Audit result fields
  // -------------------------------------------------------------------------

  /** Parsed audit result (null until workflow completes) */
  auditResult: AuditPointResult | null

  // -------------------------------------------------------------------------
  // UI control fields
  // -------------------------------------------------------------------------

  /** Flag to control visibility of thinking process in UI */
  showThinking: boolean

  // -------------------------------------------------------------------------
  // Actions
  // -------------------------------------------------------------------------

  /**
   * Update the current streaming status
   * @param status - New status to set
   */
  setStatus: (status: StreamingAuditStatus) => void

  /**
   * Set the streaming active flag
   * @param isStreaming - Whether streaming is currently active
   */
  setIsStreaming: (isStreaming: boolean) => void

  /**
   * Save the IAM authentication token
   * @param token - Token string from IAM service
   */
  setToken: (token: string) => void

  /**
   * Add a single thinking message to the messages array
   * @param message - Thinking message content
   */
  addThinkingMessage: (message: string) => void

  /**
   * Append content to the last thinking message (for performance optimization)
   * Use this for streaming content to avoid excessive state updates
   * @param content - Content to append to the last message
   */
  appendThinkingContent: (content: string) => void

  /**
   * Mark the thinking process as complete
   * Sets isThinkingComplete to true
   */
  setThinkingComplete: () => void

  /**
   * Save the final audit result
   * @param result - Parsed audit point result
   */
  setAuditResult: (result: AuditPointResult) => void

  /**
   * Set an error message and update status to 'error'
   * @param error - Error message string
   */
  setError: (error: string) => void

  /**
   * Toggle the visibility of the thinking process UI
   */
  toggleThinking: () => void

  /**
   * Reset all state to initial values
   * Clears token, messages, results, and resets status to 'idle'
   */
  reset: () => void
}

// ============================================================================
// Initial State
// ============================================================================

/**
 * Default state values for the streaming audit store
 */
const initialState = {
  status: 'idle' as StreamingAuditStatus,
  token: null,
  error: null,
  isStreaming: false,
  thinkingMessages: [],
  isThinkingComplete: false,
  auditResult: null,
  showThinking: true,
}

// ============================================================================
// Store Creation
// ============================================================================

/**
 * Streaming audit income store hook
 *
 * Provides independent state and actions for managing the income verification streaming audit workflow.
 * Integrates with Redux DevTools for debugging in development.
 *
 * @example
 * ```tsx
 * const { status, thinkingMessages, addThinkingMessage } = useStreamingAuditIncomeStore()
 * ```
 */
export const useStreamingAuditIncomeStore = create<StreamingAuditState>()(
  devtools(
    (set) => ({
      // -------------------------------------------------------------------------
      // Initial state
      // -------------------------------------------------------------------------

      ...initialState,

      // -------------------------------------------------------------------------
      // Actions
      // -------------------------------------------------------------------------

      /**
       * Update the current streaming status
       */
      setStatus: (status) =>
        set(
          { status },
          false,
          'streaming-audit-income/setStatus'
        ),

      /**
       * Set the streaming active flag (persists across component remounts)
       */
      setIsStreaming: (isStreaming) =>
        set(
          { isStreaming },
          false,
          'streaming-audit-income/setIsStreaming'
        ),

      /**
       * Save the IAM authentication token
       */
      setToken: (token) =>
        set(
          { token },
          false,
          'streaming-audit-income/setToken'
        ),

      /**
       * Add a thinking message to the messages array
       * Appends the new message to the existing array
       */
      addThinkingMessage: (message) =>
        set(
          (state) => ({
            thinkingMessages: [...state.thinkingMessages, message],
          }),
          false,
          'streaming-audit-income/addThinkingMessage'
        ),

      /**
       * Append content to the last thinking message (for performance optimization)
       * Use this for streaming content to avoid excessive state updates
       */
      appendThinkingContent: (content) =>
        set(
          (state) => {
            const messages = [...state.thinkingMessages]
            if (messages.length > 0) {
              // Append to the last message
              messages[messages.length - 1] += content
            } else {
              // If no messages yet, create a new one
              messages.push(content)
            }
            return { thinkingMessages: messages }
          },
          false,
          'streaming-audit-income/appendThinkingContent'
        ),

      /**
       * Mark the thinking process as complete
       */
      setThinkingComplete: () =>
        set(
          { isThinkingComplete: true },
          false,
          'streaming-audit-income/setThinkingComplete'
        ),

      /**
       * Save the final audit result
       */
      setAuditResult: (auditResult) =>
        set(
          { auditResult },
          false,
          'streaming-audit-income/setAuditResult'
        ),

      /**
       * Set an error message and update status to 'error'
       */
      setError: (error) =>
        set(
          { error, status: 'error' },
          false,
          'streaming-audit-income/setError'
        ),

      /**
       * Toggle the visibility of the thinking process UI
       */
      toggleThinking: () =>
        set(
          (state) => ({ showThinking: !state.showThinking }),
          false,
          'streaming-audit-income/toggleThinking'
        ),

      /**
       * Reset all state to initial values
       * Clears all data and resets status to 'idle'
       */
      reset: () =>
        set(
          { ...initialState },
          false,
          'streaming-audit-income/reset'
        ),
    }),
    {
      name: 'streaming-audit-income-store',
      enabled: process.env.NODE_ENV === 'development',
    }
  )
)
