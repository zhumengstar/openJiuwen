import { describe, it, expect } from 'vitest'
import { render, screen } from '@testing-library/react'
import { FlowCard } from '../flow-card'

describe('FlowCard', () => {
  it('renders step name', () => {
    render(<FlowCard step="材料录入" highlight="录审一体" value="打回率 50%→0" />)
    expect(screen.getByText('材料录入')).toBeInTheDocument()
  })

  it('renders highlight text', () => {
    render(<FlowCard step="材料录入" highlight="录审一体" value="打回率 50%→0" />)
    expect(screen.getByText('录审一体')).toBeInTheDocument()
  })

  it('renders value text', () => {
    render(<FlowCard step="材料录入" highlight="录审一体" value="打回率 50%→0" />)
    expect(screen.getByText('打回率 50%→0')).toBeInTheDocument()
  })

  it('applies correct background and border styles', () => {
    const { container } = render(<FlowCard step="材料录入" highlight="录审一体" value="打回率 50%→0" />)
    const card = container.firstChild as HTMLElement
    expect(card).toHaveClass('bg-card', 'border', 'border-border/50', 'rounded-xl')
  })

  it('applies correct size constraints', () => {
    const { container } = render(<FlowCard step="材料录入" highlight="录审一体" value="打回率 50%→0" />)
    const card = container.firstChild as HTMLElement
    expect(card).toHaveClass('min-w-[200px]', 'max-w-[220px]')
  })

  it('has hover effect class', () => {
    const { container } = render(<FlowCard step="材料录入" highlight="录审一体" value="打回率 50%→0" />)
    const card = container.firstChild as HTMLElement
    expect(card).toHaveClass('hover:shadow-md')
  })
})
