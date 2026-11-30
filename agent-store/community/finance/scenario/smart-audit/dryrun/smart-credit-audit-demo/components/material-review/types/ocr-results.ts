/**
 * Type definitions for OCR Results Tab Component
 */

export interface OcrCoordinates {
  x: number
  y: number
  width: number
  height: number
}

export interface OcrTransaction {
  date: string
  description: string
  amount: number
  balance: number
  type: 'credit' | 'debit'
  coordinates?: OcrCoordinates
}

export interface OcrAccountInfo {
  accountHolder: string
  accountNumber: string
  bankName: string
  period: string
  coordinates?: {
    accountHolder?: OcrCoordinates
    accountNumber?: OcrCoordinates
    bankName?: OcrCoordinates
    period?: OcrCoordinates
  }
}

export interface OcrPageData {
  pageNumber: number
  accountInfo: OcrAccountInfo
  transactions: OcrTransaction[]
}

export interface OcrResultsData {
  pages: OcrPageData[]
}

export interface FieldClickData {
  pageNumber: number
  coordinates: OcrCoordinates
}

export interface OcrResultsTabProps {
  ocrData: OcrResultsData | null
  currentPage: number
  onPageChange?: (page: number) => void
  onFieldClick?: (data: FieldClickData) => void
  onConfirm?: () => void
  isLoading?: boolean
}
