/**
 * Token Preloader Hook
 *
 * Handles preloading of IAM authentication tokens before audit workflows start.
 * Ensures token is available and cached when user initiates audit requests.
 *
 * @module lib/hooks/use-token-preloader
 */

import { useState, useEffect, useRef } from 'react'
import { tokenManager } from '@/lib/api/workflow/token-manager'

// ============================================================================
// Type Definitions
// ============================================================================

/**
 * Token preloader state
 */
export type TokenPreloaderState = 'idle' | 'loading' | 'success' | 'error'

/**
 * Token preloader return interface
 */
export interface UseTokenPreloaderReturn {
  /** Current preloader state */
  state: TokenPreloaderState
  /** Error message if token fetch failed */
  error: string | null
  /** Token string (available when state is 'success') */
  token: string | null
  /** Retry token fetch */
  retry: () => Promise<void>
}

/**
 * Token preloader options
 */
export interface UseTokenPreloaderOptions {
  /** Whether to auto-fetch token on mount (default: true) */
  autoFetch?: boolean
  /** Callback when token is successfully loaded */
  onSuccess?: (token: string) => void
  /** Callback when token fetch fails */
  onError?: (error: string) => void
}

// ============================================================================
// Hook Implementation
// ============================================================================

/**
 * Use token preloader hook
 *
 * Preloads IAM authentication token to ensure it's available when audit workflows start.
 * Token is cached by tokenManager, so subsequent calls will use cached token if valid.
 *
 * @param options - Configuration options
 * @returns Hook state and actions
 *
 * @example
 * ```tsx
 * const { state, token, error, retry } = useTokenPreloader({
 *   onSuccess: (token) => {
 *     console.log('Token loaded:', token.substring(0, 20) + '...')
 *   },
 *   onError: (error) => {
 *     console.error('Token load failed:', error)
 *   }
 * })
 *
 * if (state === 'loading') {
 *   return <div>初始化中...</div>
 * }
 *
 * if (state === 'error') {
 *   return <div>加载失败: {error} <button onClick={retry}>重试</button></div>
 * }
 *
 * return <AuditInterface />
 * ```
 */
export function useTokenPreloader(
  options: UseTokenPreloaderOptions = {}
): UseTokenPreloaderReturn {
  const { autoFetch = true, onSuccess, onError } = options

  const [state, setState] = useState<TokenPreloaderState>('idle')
  const [error, setError] = useState<string | null>(null)
  const [token, setToken] = useState<string | null>(null)

  // Track if request is in progress to prevent concurrent requests
  const isLoadingRef = useRef(false)

  /**
   * Fetch token from token manager
   */
  const fetchToken = async (): Promise<void> => {
    // Prevent concurrent requests
    if (isLoadingRef.current) {
      return
    }

    isLoadingRef.current = true
    setState('loading')
    setError(null)

    try {
      console.log('[TokenPreloader] 开始获取 token...')
      const fetchedToken = await tokenManager.getToken()
      console.log('[TokenPreloader] Token 获取成功，长度:', fetchedToken?.length)

      setToken(fetchedToken)
      setState('success')
      setError(null)

      // Call success callback
      onSuccess?.(fetchedToken)
    } catch (err) {
      const errorMessage = err instanceof Error ? err.message : '未知错误'
      console.error('[TokenPreloader] Token 获取失败:', errorMessage)

      setError(errorMessage)
      setState('error')

      // Call error callback
      onError?.(errorMessage)
    } finally {
      isLoadingRef.current = false
    }
  }

  /**
   * Retry token fetch
   */
  const retry = async (): Promise<void> => {
    await fetchToken()
  }

  // Auto-fetch on mount
  useEffect(() => {
    if (autoFetch && state === 'idle') {
      fetchToken()
    }
  }, [autoFetch])

  return {
    state,
    error,
    token,
    retry,
  }
}

// ============================================================================
// Export
// ============================================================================

export default useTokenPreloader
