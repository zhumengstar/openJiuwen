import { describe, it, expect, beforeEach } from 'vitest'
import { useMaterialCaseStore } from '../use-material-case-store'

describe('useMaterialCaseStore', () => {
  beforeEach(() => {
    useMaterialCaseStore.getState().reset()
  })

  it('should initialize with bad case state', () => {
    const { caseType } = useMaterialCaseStore.getState()
    expect(caseType).toBe('bad')
  })

  it('should switch to good case', () => {
    const { switchToGoodCase } = useMaterialCaseStore.getState()
    switchToGoodCase()

    const { caseType } = useMaterialCaseStore.getState()
    expect(caseType).toBe('good')
  })

  it('should reset to bad case', () => {
    const { switchToGoodCase, reset } = useMaterialCaseStore.getState()
    switchToGoodCase()
    reset()

    const { caseType } = useMaterialCaseStore.getState()
    expect(caseType).toBe('bad')
  })
})
