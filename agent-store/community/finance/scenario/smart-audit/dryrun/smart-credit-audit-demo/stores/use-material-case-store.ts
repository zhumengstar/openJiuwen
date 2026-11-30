import { create } from 'zustand'

type CaseType = 'bad' | 'good'

interface MaterialCaseState {
  caseType: CaseType
  switchToGoodCase: () => void
  reset: () => void
}

export const useMaterialCaseStore = create<MaterialCaseState>((set) => ({
  caseType: 'bad',
  switchToGoodCase: () => set({ caseType: 'good' }),
  reset: () => set({ caseType: 'bad' }),
}))
