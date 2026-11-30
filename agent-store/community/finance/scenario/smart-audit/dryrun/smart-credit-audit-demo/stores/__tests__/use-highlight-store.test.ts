import { renderHook, act } from '@testing-library/react'
import { useHighlightStore } from '../use-highlight-store'

describe('useHighlightStore', () => {
  beforeEach(() => {
    const { result } = renderHook(() => useHighlightStore())
    act(() => {
      result.current.clearHighlight()
    })
  })

  it('should have initial state with no active field', () => {
    const { result } = renderHook(() => useHighlightStore())

    expect(result.current.activeFieldId).toBeNull()
    expect(result.current.activeFieldPage).toBeNull()
  })

  it('should set active field', () => {
    const { result } = renderHook(() => useHighlightStore())

    act(() => {
      result.current.setActiveField('2', 1)
    })

    expect(result.current.activeFieldId).toBe('2')
    expect(result.current.activeFieldPage).toBe(1)
  })

  it('should clear highlight', () => {
    const { result } = renderHook(() => useHighlightStore())

    act(() => {
      result.current.setActiveField('2', 1)
    })

    act(() => {
      result.current.clearHighlight()
    })

    expect(result.current.activeFieldId).toBeNull()
    expect(result.current.activeFieldPage).toBeNull()
  })

  it('should switch between fields', () => {
    const { result } = renderHook(() => useHighlightStore())

    act(() => {
      result.current.setActiveField('2', 1)
    })

    expect(result.current.activeFieldId).toBe('2')
    expect(result.current.activeFieldPage).toBe(1)

    act(() => {
      result.current.setActiveField('45', 2)
    })

    expect(result.current.activeFieldId).toBe('45')
    expect(result.current.activeFieldPage).toBe(2)
  })
})
