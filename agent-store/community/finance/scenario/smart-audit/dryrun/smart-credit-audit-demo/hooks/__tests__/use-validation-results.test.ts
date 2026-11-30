import { describe, it, expect, beforeEach } from 'vitest'
import { renderHook, waitFor, act } from '@testing-library/react'
import { useValidationResults } from '../use-validation-results'
import { useMaterialCaseStore } from '@/stores/use-material-case-store'

describe('useValidationResults with case switching', () => {
  beforeEach(() => {
    useMaterialCaseStore.getState().reset()
  })

  it('should return failed validation for bad case', async () => {
    const { result } = renderHook(() => useValidationResults('test-material-id'))

    await waitFor(() => {
      expect(result.current.isLoading).toBe(false)
    })

    expect(result.current.validationData?.summary.failed).toBe(1)
    expect(result.current.validationData?.summary.passed).toBe(2)
  })

  it('should return all passed validation for good case', async () => {
    // Switch to good case first
    act(() => {
      useMaterialCaseStore.getState().switchToGoodCase()
    })

    const { result } = renderHook(() => useValidationResults('test-material-id'))

    await waitFor(() => {
      expect(result.current.isLoading).toBe(false)
    })

    expect(result.current.validationData?.summary.failed).toBe(0)
    expect(result.current.validationData?.summary.passed).toBe(3)
  })

  it('should update validation when case type changes', async () => {
    const { result } = renderHook(() => useValidationResults('test-material-id'))

    await waitFor(() => {
      expect(result.current.isLoading).toBe(false)
    })

    // Initially bad case
    expect(result.current.validationData?.summary.failed).toBe(1)

    // Switch to good case
    act(() => {
      useMaterialCaseStore.getState().switchToGoodCase()
    })

    await waitFor(() => {
      expect(result.current.validationData?.summary.failed).toBe(0)
    })
  })

  it('should have correct validation items structure for bad case', async () => {
    const { result } = renderHook(() => useValidationResults('test-material-id'))

    await waitFor(() => {
      expect(result.current.isLoading).toBe(false)
    })

    const items = result.current.validationData?.items
    expect(items).toHaveLength(3)

    // Check the failed item (image quality)
    const failedItem = items?.find(item => item.validationStatus === 'failed')
    expect(failedItem).toBeDefined()
    expect(failedItem?.id).toBe('image_quality')
    expect(failedItem?.ruleName).toBe('图像完整性')
    expect(failedItem?.affectedPages).toEqual([1, 2])
    expect(failedItem?.failureReason).toContain('反光')
  })

  it('should have correct validation items structure for good case', async () => {
    // Switch to good case first
    act(() => {
      useMaterialCaseStore.getState().switchToGoodCase()
    })

    const { result } = renderHook(() => useValidationResults('test-material-id'))

    await waitFor(() => {
      expect(result.current.isLoading).toBe(false)
    })

    const items = result.current.validationData?.items
    expect(items).toHaveLength(3)

    // All items should be passed
    items?.forEach(item => {
      expect(item.validationStatus).toBe('passed')
      expect(item.failureReason).toBeNull()
      expect(item.affectedPages).toEqual([])
    })
  })
})
