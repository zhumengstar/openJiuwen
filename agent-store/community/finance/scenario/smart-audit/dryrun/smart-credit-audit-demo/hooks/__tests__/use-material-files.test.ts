import { describe, it, expect, vi, beforeEach } from 'vitest'
import { renderHook, waitFor, act } from '@testing-library/react'
import { useMaterialFiles } from '../use-material-files'
import { useMaterialCaseStore } from '@/stores/use-material-case-store'

// Mock environment - local mode
vi.stubEnv('NEXT_PUBLIC_USE_LOCAL_DB', 'true')

// Mock supabase
vi.mock('@/lib/supabase/client', () => ({
  supabase: {
    from: vi.fn(() => ({
      select: vi.fn(() => ({
        eq: vi.fn(() => ({
          order: vi.fn(() => Promise.resolve({ data: [], error: null }))
        }))
      }))
    }))
  }
}))

describe('useMaterialFiles with case switching', () => {
  beforeEach(() => {
    // Reset store to initial state (bad case)
    useMaterialCaseStore.getState().reset()
  })

  it('should return bad case files initially (default caseType is bad)', async () => {
    const { result } = renderHook(() => useMaterialFiles('test-material-id'))

    await waitFor(() => {
      expect(result.current.isLoading).toBe(false)
    })

    // Verify initial state is bad case
    expect(useMaterialCaseStore.getState().caseType).toBe('bad')

    // All files should contain '反光流水' (bad case)
    expect(result.current.files).toHaveLength(3)
    expect(result.current.files[0].url).toContain('反光流水')
    expect(result.current.files[0].fileName).toContain('反光流水')
    expect(result.current.files[1].url).toContain('反光流水')
    expect(result.current.files[2].url).toContain('反光流水')
  })

  it('should return good case files after switching to good case', async () => {
    const { result } = renderHook(() => useMaterialFiles('test-material-id'))

    await waitFor(() => {
      expect(result.current.isLoading).toBe(false)
    })

    // Initially bad case
    expect(result.current.files[0].url).toContain('反光流水')

    // Switch to good case
    act(() => {
      useMaterialCaseStore.getState().switchToGoodCase()
    })

    // Wait for files to update
    await waitFor(() => {
      expect(result.current.files[0].url).toContain('正常流水')
    })

    // Verify all files are good case
    expect(result.current.files).toHaveLength(3)
    expect(result.current.files[0].fileName).toContain('正常流水')
    expect(result.current.files[1].url).toContain('正常流水')
    expect(result.current.files[2].url).toContain('正常流水')
  })

  it('should switch back to bad case after reset', async () => {
    // Start with good case
    act(() => {
      useMaterialCaseStore.getState().switchToGoodCase()
    })

    const { result } = renderHook(() => useMaterialFiles('test-material-id'))

    await waitFor(() => {
      expect(result.current.isLoading).toBe(false)
    })

    // Should be good case initially
    expect(result.current.files[0].url).toContain('正常流水')

    // Reset to bad case
    act(() => {
      useMaterialCaseStore.getState().reset()
    })

    // Wait for files to update
    await waitFor(() => {
      expect(result.current.files[0].url).toContain('反光流水')
    })

    // Verify all files are bad case
    expect(result.current.files[0].fileName).toContain('反光流水')
  })

  it('should have unique file IDs that include caseType', async () => {
    const { result } = renderHook(() => useMaterialFiles('test-material-id'))

    await waitFor(() => {
      expect(result.current.isLoading).toBe(false)
    })

    // Bad case IDs should include 'bad'
    expect(result.current.files[0].id).toContain('bad')

    // Switch to good case
    act(() => {
      useMaterialCaseStore.getState().switchToGoodCase()
    })

    await waitFor(() => {
      expect(result.current.files[0].id).toContain('good')
    })
  })

  it('should maintain correct page numbers across case switches', async () => {
    const { result } = renderHook(() => useMaterialFiles('test-material-id'))

    await waitFor(() => {
      expect(result.current.isLoading).toBe(false)
    })

    // Verify page numbers
    expect(result.current.files[0].pageNumber).toBe(1)
    expect(result.current.files[1].pageNumber).toBe(2)
    expect(result.current.files[2].pageNumber).toBe(3)

    // Switch case
    act(() => {
      useMaterialCaseStore.getState().switchToGoodCase()
    })

    await waitFor(() => {
      expect(result.current.files[0].url).toContain('正常流水')
    })

    // Page numbers should still be correct
    expect(result.current.files[0].pageNumber).toBe(1)
    expect(result.current.files[1].pageNumber).toBe(2)
    expect(result.current.files[2].pageNumber).toBe(3)
  })
})
