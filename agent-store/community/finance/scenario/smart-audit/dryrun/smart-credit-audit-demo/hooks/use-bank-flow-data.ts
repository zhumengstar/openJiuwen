/**
 * useBankFlowData Hook
 *
 * Centralized data management for bank flow Bad/Good case switching.
 *
 * This hook:
 * 1. Reads the current caseType from useMaterialCaseStore
 * 2. Returns the corresponding JSON data based on caseType:
 *    - caseType === 'bad' → bank-flow-bad-case.json
 *    - caseType === 'good' → bank-flow-good-case.json
 * 3. Automatically updates when caseType changes
 *
 * @example
 * ```tsx
 * function MyComponent() {
 *   const bankFlowData = useBankFlowData()
 *
 *   return (
 *     <div>
 *       <h2>{bankFlowData._meta.description}</h2>
 *       <ValidationPanel data={bankFlowData.validation} />
 *       <OcrResults data={bankFlowData.ocrResults} />
 *     </div>
 *   )
 * }
 * ```
 */

import { useMaterialCaseStore } from '@/stores/use-material-case-store'
import badCaseData from '@/data/bank-flow-bad-case.json'
import goodCaseData from '@/data/bank-flow-good-case.json'
import type { BankFlowData } from '@/types/bank-flow-data'

/**
 * Hook to get bank flow data based on current case type
 *
 * @returns {BankFlowData} Complete bank flow data including validation, OCR results, and coordinates
 */
export function useBankFlowData(): BankFlowData {
  const caseType = useMaterialCaseStore((state) => state.caseType)

  // Return good case data when caseType is 'good', otherwise return bad case data
  return (caseType === 'good' ? goodCaseData : badCaseData) as unknown as BankFlowData
}
