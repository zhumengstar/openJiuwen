import { describe, it, expect } from 'vitest'
import { render, screen } from '@testing-library/react'
import { NavigationHeader } from '@/components/homepage/navigation-header'

describe('NavigationHeader', () => {
  it('应该渲染系统管理员徽章', () => {
    render(<NavigationHeader />)
    expect(screen.getByText(/系统管理员/)).toBeInTheDocument()
  })

  it('应该在右上角显示（固定定位）', () => {
    const { container } = render(<NavigationHeader />)
    const header = container.firstChild as HTMLElement
    expect(header).toHaveClass('fixed', 'top-4', 'right-4')
  })
})
