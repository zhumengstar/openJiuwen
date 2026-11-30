/**
 * TypeScript type definitions for bank flow data (Bad/Good case)
 *
 * This file defines the complete structure of bank flow data including:
 * - Metadata about the case type
 * - Validation results
 * - OCR parsed results
 * - Field coordinates for image highlighting
 * - Document information
 */

// ============================================================================
// Metadata Types
// ============================================================================

export interface MetaData {
  caseType: 'bad' | 'good'
  description: string
  imageFiles: string[]
  createdAt?: string
  extractedAt?: string
  dataSource?: {
    validation: string
    ocr: string
    coordinates: string
  }
  source?: string
  testScenario?: string
}

// ============================================================================
// Validation Types
// ============================================================================

export type ValidationStatus = 'passed' | 'failed'

export interface ValidationSummary {
  passed: number
  failed: number
  total: number
}

export interface ValidationItem {
  id: string
  ruleName: string
  validationStatus: ValidationStatus
  failureReason: string | null
  affectedPages: number[]
  reason?: string
}

export interface ValidationData {
  summary: ValidationSummary
  items: ValidationItem[]
}

// ============================================================================
// OCR Results Types
// ============================================================================

export interface Coordinates {
  x: number
  y: number
  width: number
  height: number
}

export interface AccountInfoCoordinates {
  accountHolder: Coordinates
  accountNumber: Coordinates
  bankName: Coordinates
  period: Coordinates
}

export interface Transaction {
  date?: string
  description?: string
  amount?: number
  balance?: number
  type?: 'credit' | 'debit'
  counterparty?: string
  paymentMethod?: string
  transactionOrderNo?: string
  merchantOrderNo?: string
  transactionTime?: string
}

export interface PageAccountInfo {
  accountHolder: string
  accountNumber: string
  bankName: string
  period: string
  coordinates: AccountInfoCoordinates
}

export interface OcrPage {
  pageNumber: number
  accountInfo: PageAccountInfo
  transactions: Transaction[]
}

export interface OcrPeriod {
  start: string
  end: string
}

export interface OcrResultsData {
  pages?: OcrPage[]
  bankName?: string
  accountNumber?: string
  accountHolder?: string
  idNumber?: string
  documentNumber?: string
  currency?: string
  unit?: string
  period?: OcrPeriod
  transactions?: Transaction[]
}

// ============================================================================
// Coordinate Types
// ============================================================================

export interface FieldBbox {
  value: string
  bbox: [number, number, number, number]
  page: number
}

export interface CoordinateData {
  [fieldId: string]: FieldBbox[]
}

// ============================================================================
// Document Information Types
// ============================================================================

export interface DocumentInfo {
  编号: string
  标题: string
  姓名: string
  证件号码: string
  银行账号: string
  币种: string
}

export interface TransactionPeriod {
  开始时间: string
  结束时间: string
}

export interface ImageDimensions {
  width: number
  height: number
}

export interface QualityIssues {
  description: string
  affectedPages: number[]
  issueType: string
  severity: 'low' | 'medium' | 'high'
  recommendation: string
}

// ============================================================================
// Main Bank Flow Data Type
// ============================================================================

/**
 * Complete bank flow data structure
 * Contains all information for both bad case and good case scenarios
 */
export interface BankFlowData {
  _meta: MetaData
  imagePrefix: string
  validation: ValidationData
  ocrResults: OcrResultsData
  fieldsById?: CoordinateData
  documentInfo?: DocumentInfo
  transactionPeriod?: TransactionPeriod
  imageDimensions?: ImageDimensions
  qualityIssues?: QualityIssues
}
