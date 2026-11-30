/**
 * Workflow API Types
 *
 * Type definitions for Example Cloud ModelArts Workflow API integration.
 * Handles IAM token authentication and Server-Sent Events (SSE) streaming
 * for credit audit workflow execution.
 *
 * @module lib/api/workflow/workflow-types
 */

// ============================================================================
// SSE Event Types
// ============================================================================

/**
 * Server-Sent Event types for workflow streaming
 *
 * - `workflow_started`: Initial event when workflow execution begins
 * - `message`: Streaming messages containing reasoning or text content
 * - `workflow_finished`: Final event with complete audit results
 * - `end`: Termination event indicating stream closure
 */
export type SSEEventType = 'workflow_started' | 'message' | 'workflow_finished' | 'end'

// ============================================================================
// IAM Token Types
// ============================================================================

/**
 * IAM token request body for authentication
 *
 * Used to obtain authentication token from Example Cloud IAM service.
 * Requires user credentials and project scope.
 */
export interface IAMTokenRequest {
  /** Authentication credentials */
  auth: {
    /** Identity configuration */
    identity: {
      /** Authentication methods (e.g., ["password"]) */
      methods: string[]
      /** User password credentials */
      password: {
        user: {
          /** Domain information */
          domain: { name: string }
          /** Username */
          name: string
          /** User password */
          password: string
        }
      }
    }
    /** Project scope for token */
    scope: {
      project: {
        /** Project name (e.g., "cn-north-4") */
        name: string
        /** Optional domain name */
        domain?: { name: string }
      }
    }
  }
}

/**
 * IAM token response
 *
 * Contains the authentication token and related metadata.
 * The token should be used in the `X-Auth-Token` header for subsequent API calls.
 */
export interface IAMTokenResponse {
  /** Authentication token string */
  token: string
  /** Token expiry timestamp (Unix timestamp in milliseconds) */
  expiry: number
  /** Project ID associated with the token */
  projectId: string
}

// ============================================================================
// Workflow API Types
// ============================================================================

/**
 * Workflow execution request body (generic)
 *
 * Contains input documents for workflow processing.
 * Each workflow uses different input types.
 */
export interface WorkflowRequest<T = Record<string, string | object>> {
  /** Input documents for workflow execution */
  inputs: T
}

/**
 * Legacy workflow request type for backward compatibility
 * @deprecated Use WorkflowRequest<WorkflowInputs> instead
 */
export type LegacyWorkflowRequest = WorkflowRequest<{
  household_register_applicant: string
  marriage_certificate: string
  loan_application_form: string
  ID_card_photo: string
}>

// ============================================================================
// SSE Event Data Types
// ============================================================================

/**
 * Data payload for workflow_started event
 *
 * Indicates the workflow execution has begun.
 */
export interface WorkflowStartedData {
  /** Workflow start time (Unix timestamp in milliseconds) */
  start_time: number
}

/**
 * Data payload for message event
 *
 * Contains streaming content during workflow execution.
 * Messages can include reasoning process (AI thinking) or final text output.
 */
export interface MessageData {
  /** Main text content (used for final output) */
  text: string
  /** Reasoning/thinking process content (optional) */
  reasoning_content?: string
  /** Message index in the stream (0-based) */
  index: number
  /** Node identifier in the workflow graph */
  node_id: string
  /** Node type (e.g., "End", "Start") */
  node_type: string
  /** Human-readable node name */
  node_name: string
  /** Workflow identifier */
  workflow_id: string
  /** Workflow name */
  workflow_name: string
  /** Message creation time (Unix timestamp in milliseconds) */
  createdTime: number
}

/**
 * Workflow execution status
 */
export interface WorkflowStatus {
  /** Status code (1 = success) */
  code: number
  /** Status description (e.g., "succeeded") */
  desc: string
}

/**
 * Workflow execution outputs
 */
export interface WorkflowOutputs {
  /** Complete audit response content (typically XML format) */
  responseContent: string
}

/**
 * Data payload for workflow_finished event
 *
 * Contains the complete workflow execution results including status,
 * outputs, timing information, and execution ID.
 */
export interface WorkflowFinishedData {
  /** Execution status information */
  status: WorkflowStatus
  /** Workflow execution outputs */
  outputs: WorkflowOutputs
  /** Workflow start time (Unix timestamp in milliseconds) */
  start_time: number
  /** Workflow end time (Unix timestamp in milliseconds) */
  end_time: number
  /** Unique execution identifier */
  execution_id: string
}

/**
 * Complete Server-Sent Event structure
 *
 * Represents a single SSE message from the workflow API.
 * The `data` field type varies based on the `event` type.
 */
export interface SSEEvent {
  /** Event type discriminator */
  event: SSEEventType
  /** Event data payload (type varies by event) */
  data: WorkflowStartedData | MessageData | WorkflowFinishedData
  /** Event creation timestamp */
  createdTime: number
}

// ============================================================================
// Audit Result Types (Compatible with credit-approval.ts)
// ============================================================================

/**
 * Individual audit rule result
 *
 * Represents the evaluation of a single audit rule against the application.
 * Compatible with `RuleResult` from `types/credit-approval.ts`.
 */
export interface AuditRuleResult {
  /** Unique rule identifier */
  rule_id: string
  /** Human-readable rule description */
  rule_description: string
  /** Audit conclusion (e.g., "审核结论：通过") */
  conclusion: string
  /** Detailed reasoning for the conclusion */
  reason: string
  /** Reference to source documents (can be string or array of strings) */
  reference: string | string[]
  /** Legal or regulatory basis for the rule */
  legal_basis: string
}

/**
 * Audit point result group
 *
 * Groups related audit rules under a common audit point.
 * Compatible with `AuditPoint` from `types/credit-approval.ts`.
 */
export interface AuditPointResult {
  /** Audit point name (e.g., "借款人主体资格核实") */
  audit_point: string
  /** Array of rule results for this audit point */
  rules: AuditRuleResult[]
}

// ============================================================================
// State Management Types
// ============================================================================

/**
 * Streaming audit status states
 *
 * Represents the current state of the streaming audit process.
 * Note: Token is preloaded separately, so 'fetching_token' state is removed.
 */
export type StreamingAuditStatus =
  | 'idle'              // No active streaming operation
  | 'streaming'         // Currently receiving messages
  | 'completed'         // Streaming completed successfully
  | 'error'             // Error occurred during streaming

/**
 * Streaming audit state interface
 *
 * Manages the complete state for workflow-driven streaming audit.
 * Used with Zustand for state management.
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
}
