/**
 * ActionBar Component - Unit Tests
 *
 * 按组件实际实现重写：
 * - 底部固定操作栏（拒绝 / 通过 | 强制通过）
 * - AI 建议仅在 showAIRecommendation=true 时显示
 * - 有异常时“拒绝”带 AI 推荐标记，“通过”变为“强制通过”（需填理由）
 */

import { describe, it, expect, vi } from 'vitest'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { ActionBar } from '@/components/credit-approval/action-bar'

describe('ActionBar', () => {
  describe('AI建议文字显示', () => {
    it('should display reject recommendation when there are exceptions', () => {
      render(
        <ActionBar
          hasExceptions={true}
          exceptionCount={2}
          showAIRecommendation={true}
          onReject={vi.fn()}
          onApprove={vi.fn()}
        />
      )

      expect(screen.getByText(/AI建议：/)).toBeInTheDocument()
      expect(screen.getByText(/基于2条严重异常/)).toBeInTheDocument()
      expect(screen.getByRole('button', { name: /拒绝/ })).toBeInTheDocument()
    })

    it('should display approve recommendation when there are no exceptions', () => {
      render(
        <ActionBar
          hasExceptions={false}
          exceptionCount={0}
          showAIRecommendation={true}
          onReject={vi.fn()}
          onApprove={vi.fn()}
        />
      )

      expect(screen.getByText(/AI建议：/)).toBeInTheDocument()
      expect(screen.getByRole('button', { name: /通过/ })).toBeInTheDocument()
    })

    it('should hide AI recommendation by default (showAIRecommendation=false)', () => {
      render(
        <ActionBar
          hasExceptions={true}
          exceptionCount={2}
          onReject={vi.fn()}
          onApprove={vi.fn()}
        />
      )

      expect(screen.queryByText(/AI建议：/)).not.toBeInTheDocument()
    })

    it('should handle different exception counts correctly', () => {
      const { rerender } = render(
        <ActionBar
          hasExceptions={true}
          exceptionCount={1}
          showAIRecommendation={true}
          onReject={vi.fn()}
          onApprove={vi.fn()}
        />
      )

      expect(screen.getByText(/基于1条严重异常/)).toBeInTheDocument()

      rerender(
        <ActionBar
          hasExceptions={true}
          exceptionCount={99}
          showAIRecommendation={true}
          onReject={vi.fn()}
          onApprove={vi.fn()}
        />
      )

      expect(screen.getByText(/基于99条严重异常/)).toBeInTheDocument()
    })
  })

  describe('边界情况', () => {
    it('should handle 0 exceptions without crashing', () => {
      render(
        <ActionBar
          hasExceptions={false}
          exceptionCount={0}
          onReject={vi.fn()}
          onApprove={vi.fn()}
        />
      )

      expect(screen.getByRole('button', { name: /拒绝/ })).toBeInTheDocument()
      expect(screen.getByRole('button', { name: /^.*通过/ })).toBeInTheDocument()
    })

    it('should handle large exception counts', () => {
      render(
        <ActionBar
          hasExceptions={true}
          exceptionCount={9999}
          showAIRecommendation={true}
          onReject={vi.fn()}
          onApprove={vi.fn()}
        />
      )

      expect(screen.getByText(/基于9999条严重异常/)).toBeInTheDocument()
    })
  })

  describe('点击事件回调', () => {
    it('should call onReject when reject button clicked', async () => {
      const onReject = vi.fn()
      const user = userEvent.setup()

      render(
        <ActionBar
          hasExceptions={true}
          exceptionCount={1}
          onReject={onReject}
          onApprove={vi.fn()}
        />
      )

      await user.click(screen.getByRole('button', { name: /拒绝/ }))
      expect(onReject).toHaveBeenCalledTimes(1)
    })

    it('should call onApprove when approve button clicked', async () => {
      const onApprove = vi.fn()
      const user = userEvent.setup()

      render(
        <ActionBar
          hasExceptions={false}
          exceptionCount={0}
          onReject={vi.fn()}
          onApprove={onApprove}
        />
      )

      await user.click(screen.getByRole('button', { name: /通过/ }))
      expect(onApprove).toHaveBeenCalledTimes(1)
    })

    it('should call onApprove when force-approve button clicked with exceptions', async () => {
      const onApprove = vi.fn()
      const user = userEvent.setup()

      render(
        <ActionBar
          hasExceptions={true}
          exceptionCount={2}
          onReject={vi.fn()}
          onApprove={onApprove}
        />
      )

      await user.click(screen.getByRole('button', { name: /强制通过/ }))
      expect(onApprove).toHaveBeenCalledTimes(1)
    })
  })

  describe('无障碍访问', () => {
    it('should have meaningful buttons', () => {
      render(
        <ActionBar
          hasExceptions={true}
          exceptionCount={1}
          onReject={vi.fn()}
          onApprove={vi.fn()}
        />
      )

      expect(screen.getByRole('button', { name: /拒绝/ })).toBeInTheDocument()
      expect(screen.getByRole('button', { name: /强制通过/ })).toBeInTheDocument()
    })

    it('should have proper button semantics (native <button>)', () => {
      render(
        <ActionBar
          hasExceptions={false}
          exceptionCount={0}
          onReject={vi.fn()}
          onApprove={vi.fn()}
        />
      )

      const buttons = screen.getAllByRole('button')
      expect(buttons.length).toBe(2)
      buttons.forEach((b) => expect(b.tagName).toBe('BUTTON'))
    })

    it('should mark reject as AI recommended when exceptions exist', () => {
      render(
        <ActionBar
          hasExceptions={true}
          exceptionCount={1}
          onReject={vi.fn()}
          onApprove={vi.fn()}
        />
      )

      expect(screen.getByText('AI推荐')).toBeInTheDocument()
      expect(screen.getByText(/需填写理由/)).toBeInTheDocument()
    })
  })
})
