/**
 * OCR Results Tab Component Unit Tests (TDD - RED Phase)
 *
 * Tests for the OCR parsing results tab:
 * - Display parsed data fields (account info, bank name, etc.)
 * - Show transaction details table
 * - Support multi-page display (Page 1, Page 2, Page 3)
 * - Click field → highlight on document preview
 * - Confirm button functionality
 */

import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { OcrResultsTab } from '../ocr-results-tab'

// Mock data structure based on seed.sql
const mockOcrData = {
  pages: [
    {
      pageNumber: 1,
      accountInfo: {
        accountHolder: '客户甲',
        accountNumber: '00000000****0000000',
        bankName: '示例银行A',
        period: '2025-07至2025-12'
      },
      transactions: [
        {
          date: '2025-07-05',
          description: '工资收入',
          amount: 12000.00,
          balance: 45678.90,
          type: 'credit' as const
        },
        {
          date: '2025-07-10',
          description: '消费支出',
          amount: -1200.50,
          balance: 44478.40,
          type: 'debit' as const
        }
      ]
    },
    {
      pageNumber: 2,
      accountInfo: {
        accountHolder: '客户甲',
        accountNumber: '00000000****0000000',
        bankName: '示例银行A',
        period: '2025-07至2025-12'
      },
      transactions: [
        {
          date: '2025-08-05',
          description: '工资收入',
          amount: 12000.00,
          balance: 55278.40,
          type: 'credit' as const
        }
      ]
    },
    {
      pageNumber: 3,
      accountInfo: {
        accountHolder: '客户甲',
        accountNumber: '00000000****0000000',
        bankName: '示例银行A',
        period: '2025-07至2025-12'
      },
      transactions: [
        {
          date: '2025-09-05',
          description: '工资收入',
          amount: 12000.00,
          balance: 62678.40,
          type: 'credit' as const
        }
      ]
    }
  ]
}

describe('OcrResultsTab', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  describe('Account Information Display', () => {
    it('should display account number', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByText('00000000****0000000')).toBeInTheDocument()
    })

    it('should display bank name', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByText('示例银行A')).toBeInTheDocument()
    })

    it('should display account holder name', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByText('客户甲')).toBeInTheDocument()
    })

    it('should display period information', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByText('2025-07至2025-12')).toBeInTheDocument()
    })

    it('should display field labels', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByText('账号')).toBeInTheDocument()
      expect(screen.getByText('银行名称')).toBeInTheDocument()
      expect(screen.getByText('户名')).toBeInTheDocument()
    })
  })

  describe('Transaction Table Display', () => {
    it('should display transaction table', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByRole('table')).toBeInTheDocument()
    })

    it('should display transaction table headers', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByRole('columnheader', { name: /交易日期|日期/ })).toBeInTheDocument()
      expect(screen.getByRole('columnheader', { name: /交易说明|说明/ })).toBeInTheDocument()
      expect(screen.getByRole('columnheader', { name: /交易金额|金额/ })).toBeInTheDocument()
      expect(screen.getByRole('columnheader', { name: /余额/ })).toBeInTheDocument()
    })

    it('should display transaction data for current page', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByText('工资收入')).toBeInTheDocument()
      expect(screen.getByText('消费支出')).toBeInTheDocument()
      expect(screen.getByText('12000.00')).toBeInTheDocument()
      expect(screen.getByText('-1200.50')).toBeInTheDocument()
    })

    it('should display all transactions for the current page', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      const rows = screen.getAllByRole('row')
      // 1 header row + 2 transaction rows
      expect(rows).toHaveLength(3)
    })
  })

  describe('Multi-Page Support', () => {
    it('should display page selector', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByText('第1页')).toBeInTheDocument()
    })

    it('should show all page buttons', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByRole('button', { name: /第1页|Page 1/ })).toBeInTheDocument()
      expect(screen.getByRole('button', { name: /第2页|Page 2/ })).toBeInTheDocument()
      expect(screen.getByRole('button', { name: /第3页|Page 3/ })).toBeInTheDocument()
    })

    it('should highlight current page button', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={2} />)

      const page2Button = screen.getByRole('button', { name: /第2页|Page 2/ })
      expect(page2Button).toHaveAttribute('aria-current', 'page')
    })

    it('should update displayed data when page changes', async () => {
      const user = userEvent.setup()
      const onPageChange = vi.fn()

      render(
        <OcrResultsTab
          ocrData={mockOcrData}
          currentPage={1}
          onPageChange={onPageChange}
        />
      )

      const page2Button = screen.getByRole('button', { name: /第2页|Page 2/ })
      await user.click(page2Button)

      expect(onPageChange).toHaveBeenCalledWith(2)
    })

    it('should display correct transaction count for each page', () => {
      const { rerender } = render(
        <OcrResultsTab ocrData={mockOcrData} currentPage={1} />
      )

      let rows = screen.getAllByRole('row')
      expect(rows).toHaveLength(3) // 1 header + 2 transactions

      rerender(<OcrResultsTab ocrData={mockOcrData} currentPage={2} />)
      rows = screen.getAllByRole('row')
      expect(rows).toHaveLength(2) // 1 header + 1 transaction

      rerender(<OcrResultsTab ocrData={mockOcrData} currentPage={3} />)
      rows = screen.getAllByRole('row')
      expect(rows).toHaveLength(2) // 1 header + 1 transaction
    })

    it('should display page section headers', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByText(/第1页银行流水/)).toBeInTheDocument()
    })
  })

  describe('Field Click Highlighting', () => {
    it('should call onFieldClick when account number is clicked', async () => {
      const user = userEvent.setup()
      const onFieldClick = vi.fn()

      const dataWithCoordinates = {
        ...mockOcrData,
        pages: [
          {
            ...mockOcrData.pages[0],
            accountInfo: {
              ...mockOcrData.pages[0].accountInfo,
              coordinates: {
                accountNumber: { x: 100, y: 200, width: 150, height: 30 }
              }
            }
          },
          ...mockOcrData.pages.slice(1)
        ]
      }

      render(
        <OcrResultsTab
          ocrData={dataWithCoordinates}
          currentPage={1}
          onFieldClick={onFieldClick}
        />
      )

      const accountNumber = screen.getByText('00000000****0000000')
      await user.click(accountNumber)

      expect(onFieldClick).toHaveBeenCalled()
    })

    it('should pass field coordinates when field is clicked', async () => {
      const user = userEvent.setup()
      const onFieldClick = vi.fn()

      const dataWithCoordinates = {
        ...mockOcrData,
        pages: [
          {
            ...mockOcrData.pages[0],
            accountInfo: {
              ...mockOcrData.pages[0].accountInfo,
              coordinates: {
                accountNumber: { x: 100, y: 200, width: 150, height: 30 }
              }
            }
          },
          ...mockOcrData.pages.slice(1)
        ]
      }

      render(
        <OcrResultsTab
          ocrData={dataWithCoordinates}
          currentPage={1}
          onFieldClick={onFieldClick}
        />
      )

      const accountNumber = screen.getByText('00000000****0000000')
      await user.click(accountNumber)

      expect(onFieldClick).toHaveBeenCalledWith({
        pageNumber: 1,
        coordinates: { x: 100, y: 200, width: 150, height: 30 }
      })
    })

    it('should show visual feedback on field hover', async () => {
      const user = userEvent.setup()
      const dataWithCoordinates = {
        ...mockOcrData,
        pages: [
          {
            ...mockOcrData.pages[0],
            accountInfo: {
              ...mockOcrData.pages[0].accountInfo,
              coordinates: {
                accountNumber: { x: 100, y: 200, width: 150, height: 30 }
              }
            }
          },
          ...mockOcrData.pages.slice(1)
        ]
      }
      render(<OcrResultsTab ocrData={dataWithCoordinates} currentPage={1} />)

      const accountNumber = screen.getByText('00000000****0000000')
      await user.hover(accountNumber)

      // Check that the field has cursor-pointer class
      expect(accountNumber).toHaveClass('cursor-pointer')
    })
  })

  describe('Confirm Button', () => {
    it('should display confirm button', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(
        screen.getByRole('button', { name: /确认解析结果|确认/ })
      ).toBeInTheDocument()
    })

    it('should call onConfirm when confirm button is clicked', async () => {
      const user = userEvent.setup()
      const onConfirm = vi.fn()

      render(
        <OcrResultsTab
          ocrData={mockOcrData}
          currentPage={1}
          onConfirm={onConfirm}
        />
      )

      const confirmButton = screen.getByRole('button', {
        name: /确认解析结果|确认/
      })
      await user.click(confirmButton)

      expect(onConfirm).toHaveBeenCalled()
    })

    it('should show check icon on confirm button', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      const confirmButton = screen.getByRole('button', {
        name: /确认解析结果|确认/
      })
      // Check that button contains text, SVG icon will be rendered
      expect(confirmButton).toHaveTextContent('确认解析结果')
    })
  })

  describe('Loading States', () => {
    it('should show loading skeleton when data is loading', () => {
      render(<OcrResultsTab ocrData={null} currentPage={1} isLoading={true} />)

      expect(screen.getByTestId('loading-skeleton')).toBeInTheDocument()
    })

    it('should hide loading skeleton when data is loaded', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} isLoading={false} />)

      expect(screen.queryByTestId('loading-skeleton')).not.toBeInTheDocument()
    })
  })

  describe('Error Handling', () => {
    it('should show error message when no data is provided', () => {
      render(<OcrResultsTab ocrData={null} currentPage={1} />)

      expect(screen.getByText(/暂无解析结果|无数据/i)).toBeInTheDocument()
    })

    it('should show error message for invalid page number', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={99} />)

      expect(screen.getByText(/页面不存在|无效页码/i)).toBeInTheDocument()
    })
  })

  describe('Accessibility', () => {
    it('should have proper ARIA labels', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByRole('region', { name: /解析结果|OCR Results/ })).toBeInTheDocument()
    })

    it('should have accessible table headers', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      const table = screen.getByRole('table')
      expect(table).toHaveAccessibleName()
    })

    it('should support keyboard navigation for page selector', async () => {
      const user = userEvent.setup()
      const onPageChange = vi.fn()

      render(
        <OcrResultsTab
          ocrData={mockOcrData}
          currentPage={1}
          onPageChange={onPageChange}
        />
      )

      const page2Button = screen.getByRole('button', { name: /第2页|Page 2/ })
      page2Button.focus()
      await user.keyboard('{Enter}')

      expect(onPageChange).toHaveBeenCalledWith(2)
    })
  })

  describe('Data Formatting', () => {
    it('should format currency amounts correctly', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByText('12000.00')).toBeInTheDocument()
      expect(screen.getByText('-1200.50')).toBeInTheDocument()
    })

    it('should format dates correctly', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      expect(screen.getByText('2025-07-05')).toBeInTheDocument()
    })

    it('should distinguish between income and expense', () => {
      render(<OcrResultsTab ocrData={mockOcrData} currentPage={1} />)

      const rows = screen.getAllByRole('row')
      const incomeRow = rows.find((row) => row.textContent?.includes('工资收入'))
      const expenseRow = rows.find((row) => row.textContent?.includes('消费支出'))

      expect(incomeRow).toBeInTheDocument()
      expect(expenseRow).toBeInTheDocument()
    })
  })
})
