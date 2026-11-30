import { describe, it, expect } from 'vitest'
import * as HomepageComponents from '@/components/homepage'

describe('Homepage Components Index', () => {
  it('应该导出 NavigationHeader', () => {
    expect(HomepageComponents.NavigationHeader).toBeDefined()
  })

  it('应该导出 TitleSection', () => {
    expect(HomepageComponents.TitleSection).toBeDefined()
  })

  it('应该导出 FlowCard', () => {
    expect(HomepageComponents.FlowCard).toBeDefined()
  })

  it('应该导出 FlowHighlights', () => {
    expect(HomepageComponents.FlowHighlights).toBeDefined()
  })

  it('应该导出 HighlightCard', () => {
    expect(HomepageComponents.HighlightCard).toBeDefined()
  })

  it('应该导出 SystemCard', () => {
    expect(HomepageComponents.SystemCard).toBeDefined()
  })

  it('应该导出 SystemCards', () => {
    expect(HomepageComponents.SystemCards).toBeDefined()
  })

  it('应该导出 systemCards 数据', () => {
    expect(HomepageComponents.systemCards).toBeDefined()
    expect(Array.isArray(HomepageComponents.systemCards)).toBe(true)
  })
})
