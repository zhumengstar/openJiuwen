/**
 * Workflow Client Module
 *
 * Manages streaming API communication with Example Cloud ModelArts workflow service.
 * Implements SSE (Server-Sent Events) streaming for real-time credit audit processing.
 *
 * @module lib/api/workflow/workflow-client
 */

import type {
  SSEEvent,
  SSEEventType,
  WorkflowRequest,
  WorkflowStartedData,
  MessageData,
  WorkflowFinishedData,
} from './workflow-types'
import type { TokenManager } from './token-manager'

// 凭证文档 OBS 桶基址（脱敏：默认占位，真实环境用 OBS_BUCKET_BASE 环境变量注入）
const OBS_BASE = process.env.OBS_BUCKET_BASE ?? 'https://__YOUR_OBS_BUCKET_HOST__'

// ============================================================================
// Type Definitions
// ============================================================================

/**
 * Workflow API Configuration
 * Endpoint and authentication settings for ModelArts workflow service
 */
export interface WorkflowConfig {
  /** Base URL for ModelArts API */
  baseUrl: string
  /** Project ID for the workflow service */
  projectId: string
  /** Workflow ID to execute */
  workflowId: string
  /** Conversation ID for the session */
  conversationId: string
}

/**
 * Workflow Input Documents
 * HTML content from OCR processing for each credential type
 */
export interface WorkflowInputs {
  /** Household register document HTML content (户口本) */
  household_register_applicant: string
  /** Marriage certificate document HTML content (结婚证) */
  marriage_certificate: string
  /** Loan application form HTML content (贷款申请表) */
  loan_application_form: string
  /** ID card photo document HTML content (身份证) */
  ID_card_photo: string
}

/**
 * Income Verification Input
 * HTML content from OCR processing for all required documents
 */
export interface IncomeVerificationInputs {
  /** Bank statement document HTML content (银行流水) */
  bank_statement_details: string
  /** Social insurance participation document HTML content (社保参保证明) */
  social_insurance_participation_c: string
  /** Income certificate document HTML content (收入证明) */
  income_certificate: string
  /** Individual income tax payment document HTML content (个税完税证明) */
  individual_income_tax_payment_ce: string
}

/**
 * Assets Verification Input
 * HTML content from OCR processing for assets and liabilities documents
 */
export interface AssetsVerificationInputs {
  /** Real estate information inquiry document HTML content (不动产信息查询结果) */
  real_estate_information_inquiry_: string
  /** Loan settlement certificate document HTML content (贷款结清证明) */
  loan_settlement_certificate: string
  /** Real estate ownership certificate document HTML content (不动产权证书) */
  real_estate_ownership_certificat: string
}

/**
 * Debt Capacity Calculation Input
 * HTML content from OCR processing for debt capacity calculation documents
 */
export interface DebtCapacityCalculationInputs {
  /** Loan application form document HTML content (贷款申请表) */
  loan_application_form: string
  /** Bank statement document HTML content (银行流水) */
  bank_statement_details: string
  /** Individual income tax payment document HTML content (个税完税证明) */
  individual_income_tax_payment_ce: string
}

// ============================================================================
// Error Types
// ============================================================================

/**
 * Custom error class for workflow API errors
 */
export class WorkflowError extends Error {
  /** HTTP status code if available */
  statusCode?: number

  constructor(message: string, statusCode?: number) {
    super(message)
    this.name = 'WorkflowError'
    this.statusCode = statusCode
  }
}

// ============================================================================
// Constants
// ============================================================================

/**
 * Request timeout in milliseconds (5 minutes)
 */
const REQUEST_TIMEOUT = 5 * 60 * 1000

// ============================================================================
// Workflow Client Class
// ============================================================================

/**
 * Workflow API Client
 *
 * Handles streaming requests to Example Cloud ModelArts workflow service.
 * Manages SSE connection, parses streaming responses, and supports cancellation.
 *
 * @example
 * ```typescript
 * import { workflowClient } from '@/lib/api/workflow/workflow-client'
 *
 * // Stream audit results
 * for await (const event of workflowClient.streamWorkflowAudit(inputs)) {
 *   console.log(event.event, event.data)
 *
 *   if (event.event === 'workflow_finished') {
 *     console.log('Audit complete:', event.data)
 *     break
 *   }
 * }
 * ```
 */
export class WorkflowClient {
  /** Workflow API configuration */
  private config: WorkflowConfig

  /** Token manager for authentication */
  private tokenManager: TokenManager

  /**
   * Creates a new WorkflowClient instance
   *
   * @param config - Workflow API configuration
   * @param tokenManager - Token manager for IAM authentication
   */
  constructor(config: WorkflowConfig, tokenManager: TokenManager) {
    this.config = config
    this.tokenManager = tokenManager
  }

  // ========================================================================
  // Public Methods
  // ========================================================================

  /**
   * Stream workflow audit execution
   *
   * Initiates a streaming request to the ModelArts workflow API and yields
   * SSE events as they arrive. Supports real-time processing of audit results
   * and AI reasoning content.
   *
   * @param inputs - Workflow input documents (HTML content)
   * @returns AsyncGenerator yielding SSE events
   * @throws WorkflowError if token fetch fails or request cannot be initiated
   *
   * @example
   * ```typescript
   * const inputs = {
   *   household_register_applicant: '<html>...</html>',
   *   marriage_certificate: '<html>...</html>',
   *   loan_application_form: '<html>...</html>',
   *   ID_card_photo: '<html>...</html>',
   * }
   *
   * for await (const event of client.streamWorkflowAudit(inputs)) {
   *   if (event.event === 'message') {
   *     console.log('Thinking:', event.data.reasoning_content)
   *   } else if (event.event === 'workflow_finished') {
   *     console.log('Result:', event.data.outputs.responseContent)
   *   }
   * }
   * ```
   */
  async *streamWorkflowAudit(
    inputs: WorkflowInputs
  ): AsyncGenerator<SSEEvent> {
    // Create new abort controller for this stream (local, not shared)
    const abortController = new AbortController()

    try {
      // Get valid authentication token
      const token = await this.tokenManager.getToken()

      // Build request URL
      const url = this.buildRequestUrl()

      // Build request body
      const requestBody: WorkflowRequest = {
        inputs: {
          household_register_applicant: inputs.household_register_applicant,
          marriage_certificate: inputs.marriage_certificate,
          loan_application_form: inputs.loan_application_form,
          ID_card_photo: inputs.ID_card_photo,
        },
      }

      // Initiate streaming request
      const response = await this.initiateStreamRequest(
        url,
        token,
        requestBody,
        abortController.signal
      )

      // Parse and yield SSE events
      yield* this.parseSSEStream(response)

    } catch (error) {
      // Re-throw as WorkflowError
      if (error instanceof WorkflowError) {
        throw error
      }

      const message = error instanceof Error ? error.message : 'Unknown error'
      throw new WorkflowError(`Workflow stream failed: ${message}`)
    } finally {
      // Clean up: abort the request if still pending
      abortController.abort()
    }
  }

  /**
   * Stream income verification audit
   *
   * Initiates a streaming request for income level cross-verification.
   * Similar to streamWorkflowAudit but for bank statement verification.
   *
   * @param inputs - Bank statement HTML content
   * @returns AsyncGenerator yielding SSE events
   * @throws WorkflowError if token fetch fails or request cannot be initiated
   *
   * @example
   * ```typescript
   * const inputs = {
   *   bank_statement_details: '<html>...</html>',
   * }
   *
   * for await (const event of client.streamIncomeVerification(inputs)) {
   *   if (event.event === 'message') {
   *     console.log('Thinking:', event.data.reasoning_content)
   *   } else if (event.event === 'workflow_finished') {
   *     console.log('Result:', event.data.outputs.responseContent)
   *   }
   * }
   * ```
   */
  async *streamIncomeVerification(
    inputs: IncomeVerificationInputs
  ): AsyncGenerator<SSEEvent> {
    // Import the income workflow config
    const { INCOME_WORKFLOW_CONFIG } = await import('@/lib/api/workflow/mock-workflow-data')

    // Create new abort controller for this stream (local, not shared)
    const abortController = new AbortController()

    try {
      // Get valid authentication token
      const token = await this.tokenManager.getToken()

      // Build request URL with query parameters for dynamic workflow/conversation
      const url = `/api/workflow/stream?workflow_id=${INCOME_WORKFLOW_CONFIG.workflowId}&conversation_id=${INCOME_WORKFLOW_CONFIG.conversationId}`

      // Build request body - 使用固定 OBS URL
      const requestBody: WorkflowRequest = {
        inputs: {
          bank_statement_details: `${OBS_BASE}/HTML凭证内容文件/bank_statement_details.txt`,
          social_insurance_participation_c: `${OBS_BASE}/HTML凭证内容文件/social_insurance_participation_c.txt`,
          income_certificate: `${OBS_BASE}/HTML凭证内容文件/income_certificate.txt`,
          individual_income_tax_payment_ce: `${OBS_BASE}/HTML凭证内容文件/individual_income_tax_payment_ce.txt`,
        },
      }

      // Initiate streaming request
      const response = await this.initiateStreamRequest(
        url,
        token,
        requestBody,
        abortController.signal
      )

      // Parse and yield SSE events
      yield* this.parseSSEStream(response)

    } catch (error) {
      // Re-throw as WorkflowError
      if (error instanceof WorkflowError) {
        throw error
      }

      const message = error instanceof Error ? error.message : 'Unknown error'
      throw new WorkflowError(`Income verification stream failed: ${message}`)
    } finally {
      // Clean up: abort the request if still pending
      abortController.abort()
    }
  }

  /**
   * Stream assets & liabilities verification audit
   *
   * Initiates a streaming request for assets and liabilities cross-verification.
   * Similar to streamIncomeVerification but for assets and debt verification.
   *
   * @param inputs - Assets verification HTML documents (real estate info, loan settlement, ownership certificate)
   * @returns AsyncGenerator yielding SSE events
   * @throws WorkflowError if token fetch fails or request cannot be initiated
   */
  async *streamAssetsVerification(
    inputs: AssetsVerificationInputs
  ): AsyncGenerator<SSEEvent> {
    // Import the assets workflow config
    const { ASSETS_WORKFLOW_CONFIG } = await import('@/lib/api/workflow/mock-workflow-data')

    // Create new abort controller for this stream (local, not shared)
    const abortController = new AbortController()

    try {
      // Get valid authentication token
      const token = await this.tokenManager.getToken()

      // Build request URL with query parameters for dynamic workflow/conversation
      const url = `/api/workflow/stream?workflow_id=${ASSETS_WORKFLOW_CONFIG.workflowId}&conversation_id=${ASSETS_WORKFLOW_CONFIG.conversationId}`

      // Build request body - include all three required inputs
      const requestBody: WorkflowRequest = {
        inputs: {
          real_estate_information_inquiry_: inputs.real_estate_information_inquiry_,
          loan_settlement_certificate: inputs.loan_settlement_certificate,
          real_estate_ownership_certificat: inputs.real_estate_ownership_certificat,
        },
      }

      // Initiate streaming request
      const response = await this.initiateStreamRequest(
        url,
        token,
        requestBody,
        abortController.signal
      )

      // Parse and yield SSE events
      yield* this.parseSSEStream(response)

    } catch (error) {
      // Re-throw as WorkflowError
      if (error instanceof WorkflowError) {
        throw error
      }

      const message = error instanceof Error ? error.message : 'Unknown error'
      throw new WorkflowError(`Assets verification stream failed: ${message}`)
    } finally {
      // Clean up: abort the request if still pending
      abortController.abort()
    }
  }

  /**
   * Stream debt capacity calculation audit
   *
   * Initiates a streaming request for debt capacity calculation.
   * Similar to streamAssetsVerification but for debt capacity verification.
   *
   * @param inputs - Debt capacity verification HTML documents (loan form, bank statement, tax proof)
   * @returns AsyncGenerator yielding SSE events
   * @throws WorkflowError if token fetch fails or request cannot be initiated
   */
  async *streamDebtCapacityCalculation(
    inputs: DebtCapacityCalculationInputs
  ): AsyncGenerator<SSEEvent> {
    // Import the debt capacity workflow config
    const { DEBT_CAPACITY_WORKFLOW_CONFIG } = await import('@/lib/api/workflow/mock-workflow-data')

    // Create new abort controller for this stream (local, not shared)
    const abortController = new AbortController()

    try {
      // Get valid authentication token
      const token = await this.tokenManager.getToken()

      // Build request URL with query parameters for dynamic workflow/conversation
      const url = `/api/workflow/stream?workflow_id=${DEBT_CAPACITY_WORKFLOW_CONFIG.workflowId}&conversation_id=${DEBT_CAPACITY_WORKFLOW_CONFIG.conversationId}`

      // Build request body - include all three required inputs (使用固定 OBS URL)
      const requestBody: WorkflowRequest = {
        inputs: {
          loan_application_form: `${OBS_BASE}/HTML凭证内容文件/loan_application_form.txt`,
          bank_statement_details: `${OBS_BASE}/HTML凭证内容文件/bank_statement_details.txt`,
          individual_income_tax_payment_ce: `${OBS_BASE}/HTML凭证内容文件/individual_income_tax_payment_ce.txt`,
        },
      }

      // Initiate streaming request
      const response = await this.initiateStreamRequest(
        url,
        token,
        requestBody,
        abortController.signal
      )

      // Parse and yield SSE events
      yield* this.parseSSEStream(response)

    } catch (error) {
      // Re-throw as WorkflowError
      if (error instanceof WorkflowError) {
        throw error
      }

      const message = error instanceof Error ? error.message : 'Unknown error'
      throw new WorkflowError(`Debt capacity calculation stream failed: ${message}`)
    } finally {
      // Clean up: abort the request if still pending
      abortController.abort()
    }
  }

  /**
   * Stream loan rule generation
   *
   * Initiates a streaming request for loan audit rule generation.
   * This is used for generating audit rules from loan management policy documents.
   *
   * @param inputs - Loan rule generation input (loan_management policy document)
   * @returns AsyncGenerator yielding SSE events
   * @throws WorkflowError if token fetch fails or request cannot be initiated
   */
  async *streamLoanRuleGeneration(
    inputs: { loan_management: string }
  ): AsyncGenerator<SSEEvent> {
    // Import the loan rule workflow config
    const { LOAN_RULE_WORKFLOW_CONFIG } = await import('@/lib/api/workflow/loan-rule-workflow-config')

    // Create new abort controller for this stream
    const abortController = new AbortController()

    try {
      // Get valid authentication token
      const token = await this.tokenManager.getToken()

      // Build request URL with query parameters for dynamic workflow/conversation
      const url = `/api/workflow/stream?workflow_id=${LOAN_RULE_WORKFLOW_CONFIG.workflowId}&conversation_id=${LOAN_RULE_WORKFLOW_CONFIG.conversationId}`

      // Build request body - include loan_management input
      const requestBody: WorkflowRequest = {
        inputs: {
          loan_management: inputs.loan_management,
        },
      }

      // Initiate streaming request
      const response = await this.initiateStreamRequest(
        url,
        token,
        requestBody,
        abortController.signal
      )

      // Parse and yield SSE events
      for await (const event of this.parseSSEStream(response)) {
        yield event
      }

    } catch (error) {
      // Re-throw as WorkflowError
      if (error instanceof WorkflowError) {
        throw error
      }

      const message = error instanceof Error ? error.message : 'Unknown error'
      throw new WorkflowError(`Loan rule generation stream failed: ${message}`)
    } finally {
      // Clean up: abort the request if still pending
      abortController.abort()
    }
  }

  // ========================================================================
  // Private Methods
  // ========================================================================

  /**
   * Build the workflow API request URL
   *
   * Returns the Next.js API proxy URL that forwards to Example Cloud.
   * Using the proxy avoids CORS issues in browser environments.
   *
   * @returns API proxy URL string
   */
  private buildRequestUrl(): string {
    // Use Next.js API proxy instead of direct Example Cloud URL
    return '/api/workflow/stream'
  }

  /**
   * Initiate streaming request to workflow API
   *
   * Makes HTTP POST request to Next.js API proxy with token in request body.
   * The proxy forwards the request to Example Cloud, bypassing CORS restrictions.
   *
   * @param url - API proxy endpoint URL (/api/workflow/stream)
   * @param token - IAM authentication token
   * @param body - Request body containing workflow inputs
   * @param signal - AbortSignal for cancellation
   * @returns Response body as ReadableStream
   * @throws WorkflowError if request fails or response is invalid
   */
  private async initiateStreamRequest<T = Record<string, string>>(
    url: string,
    token: string,
    body: WorkflowRequest<T>,
    signal: AbortSignal
  ): Promise<ReadableStream<Uint8Array>> {
    // Set up timeout abort
    const timeoutController = new AbortController()
    const timeoutId = setTimeout(() => timeoutController.abort(), REQUEST_TIMEOUT)

    // Combine abort signals (user abort OR timeout)
    const combinedSignal = this.combineAbortSignals([signal, timeoutController.signal])

    try {
      // Prepare request body with token for API proxy
      const proxyBody = {
        inputs: body.inputs,
        token: token, // Pass token to proxy
      }

      const response = await fetch(url, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
        },
        body: JSON.stringify(proxyBody),
        signal: combinedSignal,
      })

      if (!response.ok) {
        const errorBody = await response.json().catch(() => ({ error: response.statusText }))

        // 打印详细的 403 错误信息
        if (response.status === 403) {
        }

        throw new WorkflowError(
          `Workflow API request failed with status ${response.status}: ${errorBody.error || response.statusText}`,
          response.status
        )
      }

      // Get response body stream
      const responseBody = response.body

      if (!responseBody) {
        throw new WorkflowError('Response body is null')
      }

      return responseBody

    } catch (error) {
      if (error instanceof WorkflowError) {
        throw error
      }

      if (error instanceof Error && error.name === 'AbortError') {
        // Check if it was a timeout or user abort
        if (timeoutController.signal.aborted) {
          throw new WorkflowError(`Workflow request timeout after ${REQUEST_TIMEOUT}ms`)
        }
        // User abort - this is expected behavior, don't throw error
        throw new WorkflowError('Stream was aborted by user')
      }

      const message = error instanceof Error ? error.message : 'Unknown error'
      throw new WorkflowError(`Failed to initiate stream request: ${message}`)
    } finally {
      clearTimeout(timeoutId)
    }
  }

  /**
   * Parse SSE stream and yield events
   *
   * Reads the ReadableStream line by line, parses SSE format (data: JSON),
   * and yields structured SSEEvent objects.
   *
   * @param stream - ReadableStream from fetch response
   * @yields SSEEvent objects as they arrive
   * @throws WorkflowError if stream parsing fails
   */
  private async *parseSSEStream(
    stream: ReadableStream<Uint8Array>
  ): AsyncGenerator<SSEEvent> {
    const reader = stream.getReader()
    const decoder = new TextDecoder()

    // Buffer for handling split data across chunks
    let buffer = ''
    let eventCount = 0

    try {
      while (true) {
        const { done, value } = await reader.read()

        if (done) {
          break
        }

        // Decode chunk and add to buffer
        buffer += decoder.decode(value, { stream: true })

        // Process complete lines
        const lines = buffer.split('\n')
        buffer = lines.pop() || '' // Keep last incomplete line in buffer

        for (const line of lines) {
          // Skip empty lines and comments
          if (!line.trim() || line.startsWith(':')) {
            continue
          }

          // Parse SSE data line
          if (line.startsWith('data:')) {
            const jsonStr = line.slice(5).trim()

            try {
              const event = JSON.parse(jsonStr) as SSEEvent
              eventCount++
              yield event

            } catch (parseError) {
              console.warn('[parseSSEStream] 解析失败:', jsonStr, parseError)
              // Continue processing other events
            }
          }
        }
      }
    } finally {
      reader.releaseLock()
    }
  }

  /**
   * Combine multiple AbortSignals into one
   *
   * Creates a combined signal that aborts if any of the input signals abort.
   *
   * @param signals - Array of AbortSignals to combine
   * @returns Combined AbortSignal
   */
  private combineAbortSignals(signals: AbortSignal[]): AbortSignal {
    const controller = new AbortController()

    for (const signal of signals) {
      if (signal.aborted) {
        controller.abort()
        break
      }

      signal.addEventListener('abort', () => controller.abort(), { once: true })
    }

    return controller.signal
  }
}

// ============================================================================
// Singleton Instance
// ============================================================================

/**
 * Import WorkflowConfig and TokenManager to create singleton instance
 *
 * Note: This is defined here but needs to be instantiated with actual imports
 * from the configuration and token manager modules.
 */
import { WORKFLOW_CONFIG } from './mock-workflow-data'
import { tokenManager } from './token-manager'

/**
 * Singleton WorkflowClient instance
 *
 * Pre-configured with workflow API endpoint and IAM token manager.
 * Use this instance throughout the application for workflow streaming.
 *
 * @example
 * ```typescript
 * import { workflowClient } from '@/lib/api/workflow/workflow-client'
 *
 * const inputs = {
 *   household_register_applicant: '...',
 *   marriage_certificate: '...',
 *   loan_application_form: '...',
 *   ID_card_photo: '...',
 * }
 *
 * for await (const event of workflowClient.streamWorkflowAudit(inputs)) {
 *   console.log(event)
 * }
 * ```
 */
export const workflowClient = new WorkflowClient(WORKFLOW_CONFIG, tokenManager)
