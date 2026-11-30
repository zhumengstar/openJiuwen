/**
 * Tests for useBankFlowData Hook
 *
 * Verifies that the hook correctly switches between bad and good case data
 * based on the caseType from the useMaterialCaseStore.
 */

import { describe, it, expect, beforeEach } from 'vitest'
import { renderHook } from '@testing-library/react'
import { useBankFlowData } from '../use-bank-flow-data'
import { useMaterialCaseStore } from '@/stores/use-material-case-store'
import type { BankFlowData } from '@/types/bank-flow-data'

describe('useBankFlowData', () => {
  beforeEach(() => {
    // Reset to default state before each test
    useMaterialCaseStore.getState().reset()
  })

  it('should return bad case data by default', () => {
    const { result } = renderHook(() => useBankFlowData())

    expect(result.current._meta.caseType).toBe('bad')
    expect(result.current._meta.description).toContain('反光流水')
    expect(result.current.imagePrefix).toBe('反光流水')
  })

  it('should return good case data when caseType is "good"', () => {
    // Switch to good case
    useMaterialCaseStore.getState().switchToGoodCase()

    const { result } = renderHook(() => useBankFlowData())

    expect(result.current._meta.caseType).toBe('good')
    expect(result.current._meta.description).toContain('正常流水')
    expect(result.current.imagePrefix).toBe('正常流水')
  })

  it('should return validation data structure', () => {
    const { result } = renderHook(() => useBankFlowData())

    expect(result.current.validation).toBeDefined()
    expect(result.current.validation.summary).toBeDefined()
    expect(result.current.validation.items).toBeDefined()
    expect(Array.isArray(result.current.validation.items)).toBe(true)
  })

  it('should return OCR results data structure', () => {
    const { result } = renderHook(() => useBankFlowData())

    expect(result.current.ocrResults).toBeDefined()
  })

  it('should have correct validation summary for bad case', () => {
    const { result } = renderHook(() => useBankFlowData())

    expect(result.current.validation.summary.total).toBe(2)
    expect(result.current.validation.summary.passed).toBe(1)
    expect(result.current.validation.summary.failed).toBe(1)
  })

  it('should have correct validation summary for good case', () => {
    useMaterialCaseStore.getState().switchToGoodCase()
    const { result } = renderHook(() => useBankFlowData())

    expect(result.current.validation.summary.total).toBe(2)
    expect(result.current.validation.summary.passed).toBe(2)
    expect(result.current.validation.summary.failed).toBe(0)
  })

  it('should include quality issues for bad case', () => {
    const { result } = renderHook(() => useBankFlowData())

    expect(result.current.qualityIssues).toBeDefined()
    expect(result.current.qualityIssues?.severity).toBe('high')
    expect(result.current.qualityIssues?.affectedPages).toEqual([1, 2])
  })

  it('should not include quality issues for good case', () => {
    useMaterialCaseStore.getState().switchToGoodCase()
    const { result } = renderHook(() => useBankFlowData())

    // Good case doesn't have quality issues field
    expect(result.current.qualityIssues).toBeUndefined()
  })

  it('should update data when caseType changes', () => {
    const { result, rerender } = renderHook(() => useBankFlowData())

    // Initially bad case
    expect(result.current._meta.caseType).toBe('bad')

    // Switch to good case
    useMaterialCaseStore.getState().switchToGoodCase()
    rerender()

    // Should now be good case
    expect(result.current._meta.caseType).toBe('good')
  })

  it('should satisfy BankFlowData type contract', () => {
    const { result } = renderHook(() => useBankFlowData())
    const data: BankFlowData = result.current

    // Type assertion should not throw TypeScript error
    expect(data._meta).toBeDefined()
    expect(data.imagePrefix).toBeDefined()
    expect(data.validation).toBeDefined()
    expect(data.ocrResults).toBeDefined()
  })
})
