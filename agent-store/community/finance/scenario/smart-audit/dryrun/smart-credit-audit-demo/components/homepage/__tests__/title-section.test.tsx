import { describe, it, expect } from 'vitest'
import { render, screen } from '@testing-library/react'
import { TitleSection } from '../title-section'

describe('TitleSection', () => {
  it('应该渲染主标题文本', () => {
    render(<TitleSection />)
    expect(screen.getByText('智能信贷审核系统')).toBeInTheDocument()
  })

  it('应该渲染副标题文本', () => {
    render(<TitleSection />)
    expect(screen.getByText('从材料录入到审批完成，AI全程护航')).toBeInTheDocument()
  })

  it('主标题应该使用 36px 字号和 bold 字重', () => {
    render(<TitleSection />)
    const title = screen.getByText('智能信贷审核系统')
    expect(title).toHaveClass('text-[36px]', 'font-bold')
  })

  it('副标题应该使用 16px 字号和 muted-foreground 颜色', () => {
    render(<TitleSection />)
    const subtitle = screen.getByText('从材料录入到审批完成，AI全程护航')
    expect(subtitle).toHaveClass('text-base', 'text-muted-foreground')
  })

  it('应该使用正确的间距（pt-6 pb-8）', () => {
    const { container } = render(<TitleSection />)
    const section = container.firstChild as HTMLElement
    expect(section).toHaveClass('pt-6', 'pb-8')
  })

  it('标题和副标题之间应该有 mb-2 间距', () => {
    render(<TitleSection />)
    const title = screen.getByText('智能信贷审核系统')
    expect(title).toHaveClass('mb-2')
  })
})
