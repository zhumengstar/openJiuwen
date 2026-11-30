/**
 * Streaming Audit Assets Store
 *
 * Zustand store for managing assets & liabilities verification streaming audit state.
 * This is a separate store to ensure isolation from other audit workflows.
 *
 * @module lib/stores/streaming-audit-assets-store
 */

import { create } from 'zustand'
import { devtools } from 'zustand/middleware'

// ============================================================================
// Type Definitions
// ============================================================================

/**
 * Streaming audit state structure
 */
export interface StreamingAuditAssetsState {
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
  setStatus: (status: StreamingAuditAssetsState['status']) => void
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
const initialState: StreamingAuditAssetsState = {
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
 * Create the Zustand store for assets & liabilities verification streaming audit
 *
 * @example
 * ```tsx
 * const { status, thinkingMessages, auditResult, startStreaming } = useStreamingAuditAssetsStore()
 * ```
 */
export const useStreamingAuditAssetsStore = create<StreamingAuditAssetsState>()(
  devtools(
    (set) => ({
      ...initialState,

      setStatus: (status) =>
        set({ status }, false, 'streaming-audit-assets/setStatus'),

      setIsStreaming: (isStreaming) =>
        set({ isStreaming }, false, 'streaming-audit-assets/setIsStreaming'),

      setToken: (token) =>
        set({ token }, false, 'streaming-audit-assets/setToken'),

      setError: (error) =>
        set({ error }, false, 'streaming-audit-assets/setError'),

      addThinkingMessage: (message) =>
        set(
          (state) => ({
            thinkingMessages: [...state.thinkingMessages, message],
          }),
          false,
          'streaming-audit-assets/addThinkingMessage'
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
          'streaming-audit-assets/appendThinkingContent'
        ),

      setThinkingComplete: () =>
        set({ isThinkingComplete: true }, false, 'streaming-audit-assets/setThinkingComplete'),

      setAuditResult: (result) =>
        set({ auditResult: result }, false, 'streaming-audit-assets/setAuditResult'),

      toggleThinking: () =>
        set((state) => ({ showThinking: !state.showThinking }), false, 'streaming-audit-assets/toggleThinking'),

      reset: () =>
        set(initialStateData, false, 'streaming-audit-assets/reset'),

      setIsCleanup: (value) =>
        set({ showThinking: value }, false, 'streaming-audit-assets/setIsCleanup'),
    }),
    {
      name: 'streaming-audit-assets-store',
      enabled: process.env.NODE_ENV === 'development',
    }
  )
)

// ============================================================================
// Export
// ============================================================================

export default useStreamingAuditAssetsStore
