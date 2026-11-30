/**
 * SSE Parser Module
 *
 * Parses Server-Sent Events (SSE) streams from Example Cloud ModelArts workflow API.
 * Handles streaming data chunks, extracts AI reasoning content, and builds XML results.
 *
 * @module lib/api/workflow/sse-parser
 */

import type {
  SSEEvent,
  SSEEventType,
  MessageData,
  WorkflowFinishedData,
} from './workflow-types'

// ============================================================================
// Type Definitions
// ============================================================================

/**
 * Parsed event with optional extraction results
 *
 * Extends SSEEvent with optional extracted content for convenience.
 */
export interface ParsedSSEEvent extends SSEEvent {
  /** Extracted thinking content (only for message events) */
  thinkingContent?: string | null
  /** Extracted XML result (only for workflow_finished events) */
  xmlResult?: string | null
}

// ============================================================================
// SSE Parser Class
// ============================================================================

/**
 * SSE Parser for streaming workflow events
 *
 * Parses Server-Sent Events format, handles cross-chunk data boundaries,
 * and provides utility methods for extracting specific content from events.
 *
 * @example
 * ```typescript
 * import { SSEParser } from '@/lib/api/workflow/sse-parser'
 *
 * const parser = new SSEParser()
 * const chunk = 'data:{"event":"message","data":{"text":"hello"}}\n\n'
 * const events = parser.parse(chunk)
 *
 * for (const event of events) {
 *   const thinking = parser.extractThinkingContent(event)
 *   if (thinking) {
 *     console.log('AI thinking:', thinking)
 *   }
 * }
 * ```
 */
export class SSEParser {
  /** Buffer for handling split data across chunks */
  private buffer = ''

  /** Accumulator for building complete XML from message text fields */
  private xmlBuffer = ''

  // ========================================================================
  // Public Methods
  // ========================================================================

  /**
   * Parse SSE text chunk into events
   *
   * Processes a chunk of SSE text, handles cross-chunk boundaries,
   * skips empty lines and comments, and returns parsed event objects.
   *
   * @param chunk - Raw SSE text chunk (may contain multiple lines)
   * @returns Array of parsed SSEEvent objects
   *
   * @example
   * ```typescript
   * const parser = new SSEParser()
   * const events1 = parser.parse('data:{"event":"message","data":{...}}\n')
   * const events2 = parser.parse('data:{"event":"workflow_finished",...}\n')
   * ```
   */
  parse(chunk: string): SSEEvent[] {
    const events: SSEEvent[] = []

    // Add chunk to buffer
    this.buffer += chunk

    // Split by newlines and process complete lines
    const lines = this.buffer.split('\n')
    this.buffer = lines.pop() || '' // Keep last incomplete line in buffer

    for (const line of lines) {
      const trimmed = line.trim()

      // Skip empty lines
      if (!trimmed) {
        continue
      }

      // Skip SSE comments (lines starting with ':')
      if (trimmed.startsWith(':')) {
        continue
      }

      // Parse SSE data line
      if (trimmed.startsWith('data:')) {
        const jsonStr = trimmed.slice(5).trim()
        const event = this.parseEventJSON(jsonStr)

        if (event) {
          events.push(event)
        }
      }
    }

    return events
  }

  /**
   * Extract thinking content from message event
   *
   * Extracts the AI reasoning/thinking content from a message event.
   * Returns the reasoning_content field if present, otherwise null.
   *
   * @param event - SSEEvent to extract content from
   * @returns Thinking content string or null if not a message event
   *
   * @example
   * ```typescript
   * const parser = new SSEParser()
   * for await (const event of stream) {
   *   const thinking = parser.extractThinkingContent(event)
   *   if (thinking) {
   *     console.log('AI thinking:', thinking)
   *   }
   * }
   * ```
   */
  extractThinkingContent(event: SSEEvent): string | null {
    // Only message events contain thinking content
    if (event.event !== 'message') {
      return null
    }

    const data = event.data as MessageData

    // Extract reasoning_content if present
    if (data.reasoning_content && data.reasoning_content.length > 0) {
      return data.reasoning_content
    }

    return null
  }

  /**
   * Extract XML result from workflow_finished event
   *
   * Extracts the complete audit result XML from workflow_finished event.
   * Returns the outputs.responseContent field if present, otherwise null.
   *
   * @param event - SSEEvent to extract XML from
   * @returns Complete XML string or null if not a workflow_finished event
   *
   * @example
   * ```typescript
   * const parser = new SSEParser()
   * for await (const event of stream) {
   *   const xml = parser.extractXMLResult(event)
   *   if (xml) {
   *     console.log('Final result:', xml)
   *     break
   *   }
   * }
   * ```
   */
  extractXMLResult(event: SSEEvent): string | null {
    // Only workflow_finished events contain the final XML result
    if (event.event !== 'workflow_finished') {
      return null
    }

    const data = event.data as WorkflowFinishedData

    // Extract responseContent if present
    if (data.outputs?.responseContent) {
      return data.outputs.responseContent
    }

    return null
  }

  /**
   * Accumulate text content from message events for XML building
   *
   * Some workflows stream the XML result incrementally through message events'
   * text field. This method accumulates those fragments to build the complete XML.
   *
   * @param event - SSEEvent to extract text from
   * @returns Accumulated XML content so far (or null if no text content)
   *
   * @example
   * ```typescript
   * const parser = new SSEParser()
   * for await (const event of stream) {
   *   const xmlFragment = parser.accumulateXMLContent(event)
   *   if (xmlFragment) {
   *     console.log('Building XML:', xmlFragment)
   *   }
   * }
   * // At the end, get complete XML:
   * const completeXML = parser.getAccumulatedXML()
   * ```
   */
  accumulateXMLContent(event: SSEEvent): string | null {
    // Only message events contain incremental text content
    if (event.event !== 'message') {
      return null
    }

    const data = event.data as MessageData

    // Accumulate text content
    if (data.text && data.text.length > 0) {
      this.xmlBuffer += data.text
      return this.xmlBuffer
    }

    return null
  }

  /**
   * Get accumulated XML content
   *
   * Returns the complete accumulated XML from all message events processed so far.
   *
   * @returns Complete accumulated XML string (may be empty if no text accumulated)
   *
   * @example
   * ```typescript
   * const parser = new SSEParser()
   * // Process events...
   * const xml = parser.getAccumulatedXML()
   * ```
   */
  getAccumulatedXML(): string {
    return this.xmlBuffer
  }

  /**
   * Reset the parser state
   *
   * Clears internal buffers. Useful when starting a new stream.
   *
   * @example
   * ```typescript
   * const parser = new SSEParser()
   * // Process first stream...
   * parser.reset()
   * // Process second stream...
   * ```
   */
  reset(): void {
    this.buffer = ''
    this.xmlBuffer = ''
  }

  // ========================================================================
  // Private Methods
  // ========================================================================

  /**
   * Parse SSE event JSON string
   *
   * Attempts to parse a JSON string into an SSEEvent object.
   * Handles parsing errors gracefully and returns null on failure.
   *
   * @param jsonStr - JSON string to parse
   * @returns Parsed SSEEvent or null if parsing fails
   */
  private parseEventJSON(jsonStr: string): SSEEvent | null {
    try {
      const event = JSON.parse(jsonStr) as SSEEvent

      // Validate required fields
      if (!event.event || !event.data) {
        console.warn('SSE event missing required fields:', jsonStr)
        return null
      }

      // Validate event type
      const validTypes: SSEEventType[] = ['workflow_started', 'message', 'workflow_finished', 'end']
      if (!validTypes.includes(event.event)) {
        console.warn('Unknown SSE event type:', event.event)
        return null
      }

      return event
    } catch (error) {
      console.warn('Failed to parse SSE event JSON:', jsonStr, error)
      return null
    }
  }
}

// ============================================================================
// Utility Functions
// ============================================================================

/**
 * Parse SSE chunk and extract all thinking contents
 *
 * Convenience function that parses a chunk and extracts all thinking contents
 * from message events in one call.
 *
 * @param chunk - Raw SSE text chunk
 * @returns Array of thinking content strings
 *
 * @example
 * ```typescript
 * const chunk = 'data:{"event":"message","data":{"reasoning_content":"thinking..."\n'
 * const thoughts = parseThinkingContents(chunk)
 * console.log(thoughts) // ['thinking...']
 * ```
 */
export function parseThinkingContents(chunk: string): string[] {
  const parser = new SSEParser()
  const events = parser.parse(chunk)
  const thoughts: string[] = []

  for (const event of events) {
    const thinking = parser.extractThinkingContent(event)
    if (thinking) {
      thoughts.push(thinking)
    }
  }

  return thoughts
}

/**
 * Parse SSE chunk and extract XML result if available
 *
 * Convenience function that parses a chunk and returns the XML result
 * if a workflow_finished event is present.
 *
 * @param chunk - Raw SSE text chunk
 * @returns XML result string or null if not found
 *
 * @example
 * ```typescript
 * const chunk = 'data:{"event":"workflow_finished","data":{"outputs":{"responseContent":"<xml>..."\n'
 * const xml = parseXMLResult(chunk)
 * console.log(xml) // '<xml>...'
 * ```
 */
export function parseXMLResult(chunk: string): string | null {
  const parser = new SSEParser()
  const events = parser.parse(chunk)

  for (const event of events) {
    const xml = parser.extractXMLResult(event)
    if (xml) {
      return xml
    }
  }

  return null
}

/**
 * Create a streaming SSE processor
 *
 * Factory function that creates a new SSEParser instance for processing
 * streaming SSE data.
 *
 * @returns New SSEParser instance
 *
 * @example
 * ```typescript
 * const parser = createSSEProcessor()
 *
 * for await (const chunk of stream) {
 *   const events = parser.parse(chunk)
 *   for (const event of events) {
 *     // Handle event...
 *   }
 * }
 * ```
 */
export function createSSEProcessor(): SSEParser {
  return new SSEParser()
}
