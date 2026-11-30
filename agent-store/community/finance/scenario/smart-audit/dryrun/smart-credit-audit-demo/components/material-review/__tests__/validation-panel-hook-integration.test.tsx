/**
 * Test: ValidationPanel Hook Integration
 *
 * Verifies that ValidationPanel correctly uses useBankFlowData Hook
 * and responds to caseType changes.
 */

import { describe, it, expect, vi } from 'vitest'
import { render, screen } from '@testing-library/react'
import { ValidationPanel } from '../validation-panel'
import * as useBankFlowDataModule from '@/hooks/use-bank-flow-data'
import type { BankFlowData } from '@/types/bank-flow-data'

// Mock dependencies
vi.mock('next/navigation', () => ({
  useRouter: () => ({
    push: vi.fn(),
  }),
}))

vi.mock('@/hooks/use-toast', () => ({
  useToast: () => ({
    toast: vi.fn(),
  }),
}))

vi.mock('@/lib/stores/notification-store', () => ({
  useNotificationStore: () => vi.fn(),
}))

describe('ValidationPanel Hook Integration', () => {
  it('should use useBankFlowData Hook to get validation data', () => {
    // Create spy on useBankFlowData
    const useBankFlowDataSpy = vi.spyOn(useBankFlowDataModule, 'useBankFlowData')

    // Mock return value
    const mockBadCaseData: Partial<BankFlowData> = {
      validation: {
        summary: {
          passed: 2,
          failed: 1,
          total: 3,
        },
        items: [
          {
            id: 'image_quality',
            ruleName: '图像完整性',
            validationStatus: 'failed',
            failureReason: '图像存在反光问题',
            affectedPages: [2, 3],
          },
        ],
      },
    }

    useBankFlowDataSpy.mockReturnValue(mockBadCaseData as BankFlowData)

    // Render component
    render(<ValidationPanel materialId="test-123" />)

    // Verify Hook was called
    expect(useBankFlowDataSpy).toHaveBeenCalled()

    // Verify validation data is used (check for failure reason text)
    expect(screen.getByText(/图像存在反光问题/)).toBeInTheDocument()
  })

  it('should respond to validation data changes from Hook', () => {
    const useBankFlowDataSpy = vi.spyOn(useBankFlowDataModule, 'useBankFlowData')

    // First render with bad case data
    const mockBadCaseData: Partial<BankFlowData> = {
      validation: {
        summary: {
          passed: 2,
          failed: 1,
          total: 3,
        },
        items: [
          {
            id: 'image_quality',
            ruleName: '图像完整性',
            validationStatus: 'failed',
            failureReason: 'Bad case failure',
            affectedPages: [2, 3],
          },
        ],
      },
    }

    useBankFlowDataSpy.mockReturnValue(mockBadCaseData as BankFlowData)

    const { rerender } = render(<ValidationPanel materialId="test-123" />)

    // Verify bad case data is displayed
    expect(screen.getByText(/Bad case failure/)).toBeInTheDocument()

    // Update to good case data
    const mockGoodCaseData: Partial<BankFlowData> = {
      validation: {
        summary: {
          passed: 3,
          failed: 0,
          total: 3,
        },
        items: [
          {
            id: 'image_quality',
            ruleName: '图像完整性',
            validationStatus: 'passed',
            failureReason: null,
            affectedPages: [],
          },
        ],
      },
    }

    useBankFlowDataSpy.mockReturnValue(mockGoodCaseData as BankFlowData)

    // Rerender to trigger useEffect
    rerender(<ValidationPanel materialId="test-123" />)

    // Verify good case data is displayed (no failure text)
    expect(screen.queryByText(/Bad case failure/)).not.toBeInTheDocument()
  })

  it('should not use hardcoded MOCK_VALIDATION_DATA anymore', () => {
    // Read component source to verify MOCK_VALIDATION_DATA is removed
    const componentSource = require('fs').readFileSync(
      require('path').join(__dirname, '../validation-panel.tsx'),
      'utf-8'
    )

    // Verify MOCK_VALIDATION_DATA constant is not in the file
    expect(componentSource).not.toContain('MOCK_VALIDATION_DATA')

    // Verify useBankFlowData Hook is imported
    expect(componentSource).toContain('useBankFlowData')
  })
})
