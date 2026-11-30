import { create } from 'zustand'

interface HighlightState {
  activeFieldId: string | null
  activeFieldPage: number | null
  setActiveField: (fieldId: string, page: number) => void
  clearHighlight: () => void
}

export const useHighlightStore = create<HighlightState>((set) => ({
  activeFieldId: null,
  activeFieldPage: null,
  setActiveField: (fieldId: string, page: number) =>
    set({ activeFieldId: fieldId, activeFieldPage: page }),
  clearHighlight: () =>
    set({ activeFieldId: null, activeFieldPage: null })
}))
