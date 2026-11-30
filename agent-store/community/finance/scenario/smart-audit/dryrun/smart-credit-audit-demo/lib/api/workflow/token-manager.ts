/**
 * IAM Token Manager Module
 *
 * Manages authentication tokens for Example Cloud Identity and Access Management (IAM).
 * Implements token caching, automatic refresh before expiry, and retry logic for failed requests.
 *
 * @module token-manager
 */

import { IAM_CONFIG } from './mock-workflow-data'

// ============================================================================
// Type Definitions
// ============================================================================

/**
 * IAM Configuration Interface
 * Credentials and endpoint settings for Example Cloud IAM
 */
export interface IAMConfig {
  /** IAM authentication endpoint URL */
  iamUrl: string
  /** Domain/Organization name in Example Cloud */
  domain: string
  /** IAM username */
  username: string
  /** IAM user password */
  password: string
  /** Project name for scoping the token */
  projectName: string
}

/**
 * Token Cache Interface
 * Stores cached token with expiry timestamp
 */
export interface TokenCache {
  /** The IAM token string */
  token: string
  /** Expiry timestamp in milliseconds (Unix timestamp) */
  expiry: number
}

/**
 * IAM Token Request Body
 * JSON structure for requesting IAM tokens
 */
interface IAMTokenRequest {
  auth: {
    identity: {
      methods: string[]
      password: {
        user: {
          domain: { name: string }
          name: string
          password: string
        }
      }
    }
    scope: {
      project: {
        name: string
        domain: { name: string }
      }
    }
  }
}

/**
 * IAM Token Response Body
 * JSON structure returned by IAM token endpoint
 */
interface IAMTokenResponse {
  token: {
    expires_at: string
    issued_at: string
    methods: string[]
    user: {
      domain: { name: string }
      id: string
      name: string
      password_expires_at: string
    }
    project: {
      domain: { id: string; name: string }
      id: string
      name: string
    }
    roles: Array<{ name: string; id: string }>
  }
}

// ============================================================================
// Constants
// ============================================================================

/**
 * Token refresh buffer (10 minutes in milliseconds)
 * Token will be refreshed this amount of time before actual expiry
 */
const REFRESH_BUFFER = 10 * 60 * 1000

/**
 * Maximum retry attempts for failed token requests
 */
const MAX_RETRY_ATTEMPTS = 3

/**
 * Delay between retry attempts (2 seconds)
 */
const RETRY_DELAY = 2000

/**
 * Request timeout in milliseconds (30 seconds)
 */
const REQUEST_TIMEOUT = 30000

// ============================================================================
// Token Manager Class
// ============================================================================

/**
 * IAM Token Manager
 *
 * Manages the lifecycle of IAM authentication tokens including:
 * - Fetching new tokens from Example Cloud IAM
 * - Caching tokens with expiry management
 * - Automatic refresh before expiry
 * - Retry logic for failed requests
 *
 * @example
 * ```typescript
 * import { tokenManager } from '@/lib/api/workflow/token-manager'
 *
 * // Get token (automatically cached and refreshed)
 * const token = await tokenManager.getToken()
 *
 * // Clear cache (force refresh on next request)
 * tokenManager.clearCache()
 * ```
 */
export class TokenManager {
  /** IAM configuration credentials */
  private config: IAMConfig

  /** Cached token with expiry information */
  private tokenCache: TokenCache | null = null

  /** Pending token request promise (for preventing concurrent requests) */
  private pendingTokenRequest: Promise<{ token: string; expiry: number }> | null = null

  /**
   * Creates a new TokenManager instance
   *
   * @param config - IAM configuration object containing credentials and endpoint
   */
  constructor(config: IAMConfig) {
    this.config = config
  }

  // ========================================================================
  // Public Methods
  // ========================================================================

  /**
   * Get a valid IAM token
   *
   * Returns a cached token if valid, otherwise fetches a new one.
   * Automatically refreshes token if it's within 10 minutes of expiry.
   * Prevents concurrent requests by sharing the same promise.
   *
   * @returns Promise resolving to the IAM token string
   * @throws Error if token fetch fails after all retry attempts
   *
   * @example
   * ```typescript
   * const token = await tokenManager.getToken()
   * console.log('Token ready, length:', token.length)
   * ```
   */
  async getToken(): Promise<string> {
    // Check if cached token is still valid
    if (this.isTokenValid()) {
      return this.tokenCache!.token
    }

    // 如果已经有正在进行的请求，返回同一个 promise（防止并发请求）
    if (this.pendingTokenRequest) {
      try {
        const result = await this.pendingTokenRequest
        return result.token
      } catch (error) {
        // 如果共享的请求失败，清除 pending 标志并重试
        this.pendingTokenRequest = null
        // 重新尝试获取
        return this.getToken()
      }
    }

    // 创建新的 token 请求 promise
    this.pendingTokenRequest = this.fetchNewToken()

    try {
      const { token, expiry } = await this.pendingTokenRequest
      this.tokenCache = { token, expiry }
      return token
    } finally {
      // 清除 pending 标志，允许后续请求
      this.pendingTokenRequest = null
    }
  }

  /**
   * Clear the cached token
   *
   * Forces a new token fetch on the next `getToken()` call.
   * Useful when you want to ensure a fresh token or after authentication changes.
   *
   * @example
   * ```typescript
   * // Invalidate current token
   * tokenManager.clearCache()
   *
   * // Next call will fetch a new token
   * const newToken = await tokenManager.getToken()
   * ```
   */
  clearCache(): void {
    this.tokenCache = null
    this.pendingTokenRequest = null
  }

  // ========================================================================
  // Private Methods
  // ========================================================================

  /**
   * Check if cached token is still valid
   *
   * Token is considered valid if:
   * - Cache exists
   * - Current time is before expiry (minus 10 minute buffer)
   *
   * @returns true if token is valid and can be used, false otherwise
   */
  private isTokenValid(): boolean {
    const now = Date.now()

    if (!this.tokenCache) {
      return false
    }

    const bufferExpiry = this.tokenCache.expiry - REFRESH_BUFFER
    return now < bufferExpiry
  }

  /**
   * Fetch a new IAM token from Example Cloud
   *
   * Implements retry logic with exponential backoff:
   * - Attempts up to 3 times on failure
   * - Waits 2 seconds between retries
   * - 30 second timeout per request
   *
   * @returns Promise resolving to token and expiry timestamp
   * @throws Error if all retry attempts fail
   */
  private async fetchNewToken(): Promise<{ token: string; expiry: number }> {
    let lastError: Error | null = null

    // Retry loop
    for (let attempt = 1; attempt <= MAX_RETRY_ATTEMPTS; attempt++) {
      try {
        const result = await this.attemptFetch()
        return result
      } catch (error) {
        lastError = error as Error
        console.error(`[TokenManager] Token fetch attempt ${attempt}/${MAX_RETRY_ATTEMPTS} failed:`, error)

        // Don't retry after the last attempt
        if (attempt < MAX_RETRY_ATTEMPTS) {
          await this.delay(RETRY_DELAY)
        }
      }
    }

    // All attempts failed
    const finalError = new Error(
      `Failed to fetch IAM token after ${MAX_RETRY_ATTEMPTS} attempts: ${lastError?.message}`
    )
    console.error(`[TokenManager] All token fetch attempts failed:`, finalError)
    throw finalError
  }

  /**
   * Attempt to fetch token from IAM endpoint
   *
   * Makes HTTP POST request to Next.js API proxy (which forwards to Example Cloud IAM).
   * The API proxy bypasses CORS restrictions.
   *
   * @returns Promise resolving to token string and expiry timestamp
   * @throws Error if request fails or response is invalid
   */
  private async attemptFetch(): Promise<{ token: string; expiry: number }> {
    const controller = new AbortController()
    const timeoutId = setTimeout(() => controller.abort(), REQUEST_TIMEOUT)

    try {
      // Use Next.js API proxy instead of direct request to avoid CORS
      const response = await fetch('/api/workflow/token', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
        },
        signal: controller.signal,
      })

      if (!response.ok) {
        const errorBody = await response.json().catch(() => ({ error: 'Unknown error' }))
        throw new Error(
          `IAM token request failed with status ${response.status}: ${errorBody.error || response.statusText}`
        )
      }

      // Parse response body - API proxy returns { token } directly
      const responseBody = await response.json()
      const token = responseBody.token

      if (!token) {
        console.error('[TokenManager] Token not found in proxy response:', responseBody)
        throw new Error('Token not found in proxy response')
      }

      // Calculate expiry: 24 hours from now (Example Cloud tokens are valid for 24h)
      const expiry = Date.now() + 24 * 60 * 60 * 1000

      return { token, expiry }
    } catch (error) {
      if (error instanceof Error && error.name === 'AbortError') {
        console.error('[TokenManager] Token request timeout after', REQUEST_TIMEOUT, 'ms')
        throw new Error(
          `IAM token request timeout after ${REQUEST_TIMEOUT}ms`
        )
      }

      throw error
    } finally {
      clearTimeout(timeoutId)
    }
  }

  /**
   * Build IAM token request body
   *
   * Constructs the JSON payload required for IAM authentication.
   *
   * @returns Formatted request body matching Example Cloud IAM API specification
   */
  private buildRequestBody(): IAMTokenRequest {
    return {
      auth: {
        identity: {
          methods: ['password'],
          password: {
            user: {
              domain: { name: this.config.domain },
              name: this.config.username,
              password: this.config.password,
            },
          },
        },
        scope: {
          project: {
            name: this.config.projectName,
            domain: { name: this.config.domain },
          },
        },
      },
    }
  }

  /**
   * Delay utility for retry logic
   *
   * Creates a promise that resolves after the specified duration.
   *
   * @param ms - Milliseconds to delay
   * @returns Promise that resolves after delay
   */
  private delay(ms: number): Promise<void> {
    return new Promise(resolve => setTimeout(resolve, ms))
  }
}

// ============================================================================
// Singleton Instance
// ============================================================================

/**
 * Singleton TokenManager instance
 *
 * Pre-configured with IAM credentials from mock-workflow-data.
 * Use this instance throughout the application to ensure token caching works properly.
 *
 * @example
 * ```typescript
 * import { tokenManager } from '@/lib/api/workflow/token-manager'
 *
 * // Get token for API requests
 * const token = await tokenManager.getToken()
 * ```
 */
export const tokenManager = new TokenManager(IAM_CONFIG)
