import { describe, it, expect } from 'vitest'
import { render, screen } from '@testing-library/react'
import { FlowHighlights } from '../flow-highlights'

// 组件实际实现：四个 AI 能力卡片（AI辅助录入 / AI预审 / AI辅助审核 / AI规则生成）
describe('FlowHighlights', () => {
  it('应该渲染四个能力卡片', () => {
    const { container } = render(<FlowHighlights />)
    const cards = container.querySelectorAll('.flex-1')
    expect(cards).toHaveLength(4)
  })

  describe('AI辅助录入卡片', () => {
    it('应该显示正确的内容', () => {
      render(<FlowHighlights />)
      expect(screen.getByText('AI辅助录入')).toBeInTheDocument()
      expect(screen.getByText('减少90%人工录入工作量')).toBeInTheDocument()
      expect(screen.getByText('多模态增强AI实现新单据1小时极速适配')).toBeInTheDocument()
    })
  })

  describe('AI预审卡片', () => {
    it('应该显示正确的内容', () => {
      render(<FlowHighlights />)
      expect(screen.getByText('AI预审')).toBeInTheDocument()
      expect(screen.getByText('智能拦截错漏，资料退回率直降30%')).toBeInTheDocument()
      expect(screen.getByText('当场纠错，缩短无效等待周期1-2天')).toBeInTheDocument()
    })
  })

  describe('AI辅助审核卡片', () => {
    it('应该显示正确的内容', () => {
      render(<FlowHighlights />)
      expect(screen.getByText('AI辅助审核')).toBeInTheDocument()
      expect(screen.getByText('效率跃升，审查耗时从3天降至1小时')).toBeInTheDocument()
      expect(screen.getByText('大模型深度推理，提供专家级决策依据')).toBeInTheDocument()
    })
  })

  describe('AI规则生成卡片', () => {
    it('应该显示正确的内容', () => {
      render(<FlowHighlights />)
      expect(screen.getByText('AI规则生成')).toBeInTheDocument()
      expect(screen.getByText('政策文档一键解析，自动转译审核规则')).toBeInTheDocument()
      expect(screen.getByText('规避人工理解差异，快速响应政策刷新')).toBeInTheDocument()
    })
  })

  it('应该使用渐变背景卡片容器', () => {
    const { container } = render(<FlowHighlights />)
    const gradientBox = container.querySelector('.bg-gradient-to-r')
    expect(gradientBox).toBeInTheDocument()
  })

  it('section 应有 py-6 内边距和 bg-background 背景', () => {
    const { container } = render(<FlowHighlights />)
    const section = container.querySelector('section')
    expect(section).toHaveClass('py-6', 'bg-background')
  })

  it('非末位卡片之间应有分隔线', () => {
    const { container } = render(<FlowHighlights />)
    const bordered = container.querySelectorAll('.border-r')
    expect(bordered.length).toBe(3)
  })
})
