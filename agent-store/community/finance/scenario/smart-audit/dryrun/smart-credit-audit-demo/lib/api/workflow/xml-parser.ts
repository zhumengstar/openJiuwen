/**
 * XML Parser for Audit Workflow Results
 *
 * Parses XML responses from the Example Cloud ModelArts workflow API into
 * structured AuditPointResult objects. Handles the audit point and rule
 * data structure with proper text cleaning and type conversion.
 *
 * @module lib/api/workflow/xml-parser
 */

import type { AuditPointResult, AuditRuleResult } from './workflow-types'

// ============================================================================
// Error Types
// ============================================================================

/**
 * Custom error for XML parsing failures
 */
export class XMLParseError extends Error {
  constructor(message: string, public readonly cause?: unknown) {
    super(`XML Parse Error: ${message}`)
    this.name = 'XMLParseError'
  }
}

// ============================================================================
// Utility Functions
// ============================================================================

/**
 * Rule ID counter for generating unique identifiers
 */
let ruleIdCounter = 0

/**
 * Generates a unique rule identifier
 *
 * @returns A unique rule ID in the format "rule_<counter>_<random>"
 */
export function generateRuleId(): string {
  return `rule_${++ruleIdCounter}_${Math.random().toString(36).substring(2, 9)}`
}

/**
 * Cleans text by removing a specific prefix if present
 *
 * @param text - The text to clean
 * @param prefix - The prefix to remove (e.g., "审核结论：")
 * @returns The cleaned text, or original if prefix not found
 */
export function cleanText(text: string, prefix: string): string {
  if (!text) return ''
  const trimmed = text.trim()
  if (trimmed.startsWith(prefix)) {
    return trimmed.slice(prefix.length).trim()
  }
  return trimmed
}

/**
 * Extracts the rule description from an audit_rule element's text content
 *
 * The rule description is expected to be in the format:
 * "审核规则X：description text"
 *
 * @param ruleElement - The XML element containing the rule
 * @returns The extracted rule description
 */
export function extractDescription(ruleElement: Element): string {
  // Get only direct text nodes (not from child elements)
  let directText = ''
  for (const child of ruleElement.childNodes) {
    if (child.nodeType === Node.TEXT_NODE) {
      directText += child.textContent || ''
    }
  }

  const trimmedText = directText.trim()

  // Match pattern: "审核规则X：description"
  // The colon can be either full-width (：) or half-width (:)
  const match = trimmedText.match(/审核规则\d+[:：]\s*(.+)/)

  if (match && match[1]) {
    return match[1].trim()
  }

  // If no pattern match, return the trimmed direct text
  return trimmedText
}

/**
 * Processes reference text into an array of reference strings
 *
 * Splits the reference text by newlines and filters out empty lines.
 * Also removes the "引用凭证内容：" prefix if present.
 *
 * @param referenceText - The raw reference text from XML
 * @returns An array of reference strings
 */
export function processReference(referenceText: string): string[] {
  // Remove the prefix if present
  const cleaned = cleanText(referenceText, '引用凭证内容：')

  // Split by newlines and filter empty lines
  const lines = cleaned
    .split('\n')
    .map(line => line.trim())
    .filter(line => line.length > 0)

  return lines
}

// ============================================================================
// Main Parser Function
// ============================================================================

/**
 * Parses audit XML string into structured AuditPointResult object
 *
 * This function takes the XML response from the workflow API and converts
 * it into a strongly-typed TypeScript object. It handles:
 *
 * - Extracting audit point name
 * - Parsing individual audit rules
 * - Cleaning text prefixes (审核结论：, 审核理由：, etc.)
 * - Converting reference text to string array
 * - Generating unique rule IDs
 *
 * @param xml - The XML string to parse (from workflow API response)
 * @returns Parsed AuditPointResult object
 * @throws {XMLParseError} If XML parsing fails or required elements are missing
 *
 * @example
 * ```typescript
 * const xml = `<audit_point>借款人主体资格核实
 *   <audit_rule>审核规则1：核对身份证姓名...
 *     <conclusion>审核结论：通过</conclusion>
 *     ...
 *   </audit_rule>
 * </audit_point>`
 *
 * const result = parseAuditXML(xml)
 * console.log(result.audit_point) // "借款人主体资格核实"
 * console.log(result.rules[0].conclusion) // "通过"
 * ```
 */
export function parseAuditXML(xml: string): AuditPointResult {
  // Validate input
  if (!xml || typeof xml !== 'string') {
    throw new XMLParseError('XML input must be a non-empty string')
  }

  // Parse XML using DOMParser (browser environment)
  const parser = new DOMParser()
  const doc = parser.parseFromString(xml, 'text/xml')

  // Check for parsing errors
  const parseError = doc.querySelector('parsererror')
  if (parseError) {
    throw new XMLParseError(
      'Failed to parse XML',
      parseError.textContent || undefined
    )
  }

  // Extract audit_point element
  const auditPointElement = doc.querySelector('audit_point')
  if (!auditPointElement) {
    throw new XMLParseError('Missing required <audit_point> element')
  }

  // Extract audit point name (only direct text content, not from child elements)
  let auditPointName = ''
  for (const child of auditPointElement.childNodes) {
    if (child.nodeType === Node.TEXT_NODE) {
      auditPointName += child.textContent || ''
    }
  }
  auditPointName = auditPointName.trim()

  if (!auditPointName) {
    throw new XMLParseError('Audit point name is empty')
  }

  // Extract all audit_rule elements
  const ruleElements = Array.from(doc.querySelectorAll('audit_rule'))
  if (ruleElements.length === 0) {
    throw new XMLParseError('No <audit_rule> elements found in audit point')
  }

  // Parse each rule
  const rules: AuditRuleResult[] = ruleElements.map((ruleElement, index) => {
    try {
      // Extract rule description (from element's direct text)
      const ruleDescription = extractDescription(ruleElement)

      // Extract conclusion
      const conclusionElement = ruleElement.querySelector('conclusion')
      const conclusionRaw = conclusionElement?.textContent?.trim() || ''
      const conclusion = cleanText(conclusionRaw, '审核结论：')

      // Extract reason
      const reasonElement = ruleElement.querySelector('reason')
      const reasonRaw = reasonElement?.textContent?.trim() || ''
      const reason = cleanText(reasonRaw, '审核理由：')

      // Extract reference
      const referenceElement = ruleElement.querySelector('reference')
      const referenceRaw = referenceElement?.textContent?.trim() || ''
      const reference = processReference(referenceRaw)

      // Extract legal basis
      const legalBasisElement = ruleElement.querySelector('rule')
      const legalBasisRaw = legalBasisElement?.textContent?.trim() || ''
      const legalBasis = cleanText(legalBasisRaw, '引用法规：')

      // Build rule result object
      return {
        rule_id: generateRuleId(),
        rule_description: ruleDescription,
        conclusion,
        reason,
        reference,
        legal_basis: legalBasis,
      }
    } catch (error) {
      console.error(`Failed to parse rule at index ${index}:`, error)
      // Return a minimal valid rule object
      return {
        rule_id: generateRuleId(),
        rule_description: '',
        conclusion: '',
        reason: '',
        reference: [],
        legal_basis: '',
      }
    }
  })

  // Validate that we have at least one rule with data
  const hasValidRules = rules.some(
    rule => rule.rule_description || rule.conclusion || rule.reason
  )

  if (!hasValidRules) {
    throw new XMLParseError('No valid audit rules found in XML')
  }

  // Return complete audit point result
  return {
    audit_point: auditPointName,
    rules,
  }
}

// ============================================================================
// Validation Helper
// ============================================================================

/**
 * Validates if a string is well-formed XML
 *
 * @param xml - The string to validate
 * @returns true if the string is valid XML, false otherwise
 */
export function isValidXML(xml: string): boolean {
  try {
    const parser = new DOMParser()
    const doc = parser.parseFromString(xml, 'text/xml')
    return !doc.querySelector('parsererror')
  } catch {
    return false
  }
}

/**
 * Validates if a string contains audit workflow XML structure
 *
 * Checks for the presence of required elements: <audit_point> and <audit_rule>
 *
 * @param xml - The string to validate
 * @returns true if the string has valid audit workflow structure, false otherwise
 */
export function isValidAuditXML(xml: string): boolean {
  if (!isValidXML(xml)) {
    return false
  }

  try {
    const result = parseAuditXML(xml)
    return result.rules.length > 0
  } catch {
    return false
  }
}
