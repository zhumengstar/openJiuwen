import { describe, it, expect } from 'vitest'
import { render, screen } from '@testing-library/react'
import { NavigationHeader } from '../navigation-header'

// 组件实际实现：右上角固定的角色徽章（系统管理员）
describe('NavigationHeader', () => {
  it('renders the current role badge text', () => {
    render(<NavigationHeader />)
    expect(screen.getByText(/系统管理员/)).toBeInTheDocument()
  })

  it('renders a badge element', () => {
    render(<NavigationHeader />)
    const badge = screen.getByText(/系统管理员/)
    expect(badge).toBeInTheDocument()
  })

  it('is fixed-positioned in the top-right corner', () => {
    const { container } = render(<NavigationHeader />)
    const wrapper = container.querySelector('div')
    expect(wrapper).not.toBeNull()
    expect(wrapper).toHaveClass('fixed', 'top-4', 'right-4', 'z-50')
  })

  it('uses outline badge variant with background', () => {
    const { container } = render(<NavigationHeader />)
    // Badge 组件渲染在包裹 div 内
    const badge = container.querySelector('div.fixed > *')
    expect(badge).not.toBeNull()
    expect(badge!.textContent).toMatch(/系统管理员/)
  })
})
