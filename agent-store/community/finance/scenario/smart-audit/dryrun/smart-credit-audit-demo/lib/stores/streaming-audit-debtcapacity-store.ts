/**
 * Streaming Audit Debt Capacity Store
 *
 * Zustand store for managing debt capacity calculation streaming audit state.
 * This is a separate store to ensure isolation from other audit workflows.
 *
 * @module lib/stores/streaming-audit-debtcapacity-store
 */

import { create } from 'zustand'
import { devtools } from 'zustand/middleware'

// ============================================================================
// Type Definitions
// ============================================================================

/**
 * Streaming audit state structure
 */
export interface StreamingAuditDebtCapacityState {
  // ------------------------------------------------------------------------- State
  /** Current streaming status */
  status: 'idle' | 'fetching_token' | 'streaming' | 'completed' | 'error'
  /** IAM authentication token */
  token: string | null
  /** Error message if any */
  error: string | null
  /** Flag indicating if streaming is currently active (persists across component remounts) */
  isStreaming: boolean
  /** Array of AI thinking messages */
  thinkingMessages: string[]
  /** Flag indicating if thinking process is complete */
  isThinkingComplete: boolean
  /** Final audit result */
  auditResult: any
  /** Flag to control thinking process visibility */
  showThinking: boolean

  // ------------------------------------------------------------------------- Actions
  /** Set current streaming status */
  setStatus: (status: StreamingAuditDebtCapacityState['status']) => void
  /** Set the streaming active flag */
  setIsStreaming: (isStreaming: boolean) => void
  /** Set IAM authentication token */
  setToken: (token: string | null) => void
  /** Set error message */
  setError: (error: string | null) => void
  /** Add a thinking message */
  addThinkingMessage: (message: string) => void
  /** Append content to last thinking message (performance) */
  appendThinkingContent: (content: string) => void
  /** Mark thinking as complete */
  setThinkingComplete: () => void
  /** Set final audit result */
  setAuditResult: (result: any) => void
  /** Toggle thinking process visibility */
  toggleThinking: () => void
  /** Reset all state to initial values */
  reset: () => void
  /** Set cleanup flag (for internal use) */
  setIsCleanup: (value: boolean) => void
}

// ============================================================================
// Initial State
// ============================================================================

/**
 * Initial state for the streaming audit store (data only, no actions)
 */
const initialStateData = {
  status: 'idle' as const,
  token: null as string | null,
  error: null as string | null,
  isStreaming: false,
  thinkingMessages: [] as string[],
  isThinkingComplete: false,
  auditResult: null,
  showThinking: true,
}

/**
 * Initial state for the streaming audit store (with actions placeholder)
 * Note: Zustand store combines this with action functions
 */
const initialState: StreamingAuditDebtCapacityState = {
  ...initialStateData,

  // Actions (placeholder functions, will be overridden by Zustand)
  setStatus: () => {},
  setIsStreaming: () => {},
  setToken: () => {},
  setError: () => {},
  addThinkingMessage: () => {},
  appendThinkingContent: () => {},
  setThinkingComplete: () => {},
  setAuditResult: () => {},
  toggleThinking: () => {},
  reset: () => {},
  setIsCleanup: () => {},
}

// ============================================================================
// Store Creation
// ============================================================================

/**
 * Create the Zustand store for debt capacity calculation streaming audit
 *
 * @example
 * ```tsx
 * const { status, thinkingMessages, auditResult, startStreaming } = useStreamingAuditDebtCapacityStore()
 * ```
 */
export const useStreamingAuditDebtCapacityStore = create<StreamingAuditDebtCapacityState>()(
  devtools(
    (set) => ({
      ...initialState,

      setStatus: (status) =>
        set({ status }, false, 'streaming-audit-debtcapacity/setStatus'),

      setIsStreaming: (isStreaming) =>
        set({ isStreaming }, false, 'streaming-audit-debtcapacity/setIsStreaming'),

      setToken: (token) =>
        set({ token }, false, 'streaming-audit-debtcapacity/setToken'),

      setError: (error) =>
        set({ error }, false, 'streaming-audit-debtcapacity/setError'),

      addThinkingMessage: (message) =>
        set(
          (state) => ({
            thinkingMessages: [...state.thinkingMessages, message],
          }),
          false,
          'streaming-audit-debtcapacity/addThinkingMessage'
        ),

      appendThinkingContent: (content) =>
        set(
          (state) => {
            const messages = [...state.thinkingMessages]
            if (messages.length > 0) {
              messages[messages.length - 1] += content
            } else {
              messages.push(content)
            }
            return { thinkingMessages: messages }
          },
          false,
          'streaming-audit-debtcapacity/appendThinkingContent'
        ),

      setThinkingComplete: () =>
        set({ isThinkingComplete: true }, false, 'streaming-audit-debtcapacity/setThinkingComplete'),

      setAuditResult: (result) =>
        set({ auditResult: result }, false, 'streaming-audit-debtcapacity/setAuditResult'),

      toggleThinking: () =>
        set((state) => ({ showThinking: !state.showThinking }), false, 'streaming-audit-debtcapacity/toggleThinking'),

      reset: () =>
        set(initialStateData, false, 'streaming-audit-debtcapacity/reset'),

      setIsCleanup: (value) =>
        set({ showThinking: value }, false, 'streaming-audit-debtcapacity/setIsCleanup'),
    }),
    {
      name: 'streaming-audit-debtcapacity-store',
      enabled: process.env.NODE_ENV === 'development',
    }
  )
)

// ============================================================================
// Export
// ============================================================================

export default useStreamingAuditDebtCapacityStore
