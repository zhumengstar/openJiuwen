import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from '@testing-library/react'
import { PolicyFileSelectorDialog } from './policy-file-selector-dialog'

// Mock API
vi.mock('@/lib/api/rule-configuration', () => ({
  getAvailablePolicyFiles: vi.fn().mockResolvedValue([
    {
      id: 'policy-personal-loan-mgmt',
      name: '《个人贷款管理办法》.txt',
      source: '示例金融监督管理总局',
      category: '个人贷款',
      filePath: 'test/path1.txt'
    },
    {
      id: 'policy-sme-subsidy-2026',
      name: '《关于实施中小微企业贷款贴息政策的通知》.txt',
      source: '财政部 财金〔2026〕4号',
      category: '企业贷款',
      filePath: 'test/path2.txt'
    },
    {
      id: 'policy-sme-financial-service',
      name: '《商业银行小微企业金融服务监管评价办法》.txt',
      source: '示例金融监督管理总局',
      category: '企业贷款',
      filePath: 'test/path3.txt'
    }
  ])
}))

describe('PolicyFileSelectorDialog Component', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('should not render when closed', () => {
    const { container } = render(
      <PolicyFileSelectorDialog
        open={false}
        onClose={() => {}}
        onSelect={() => {}}
      />
    )
    expect(container.querySelector('[role="dialog"]')).not.toBeInTheDocument()
  })

  it('should render dialog when open', async () => {
    render(
      <PolicyFileSelectorDialog
        open={true}
        onClose={() => {}}
        onSelect={() => {}}
      />
    )

    await waitFor(() => {
      expect(screen.getByText('选择政策文件')).toBeInTheDocument()
      expect(screen.getByText('📁 可用政策文件')).toBeInTheDocument()
    })
  })

  it('should display policy files with categories', async () => {
    render(
      <PolicyFileSelectorDialog
        open={true}
        onClose={() => {}}
        onSelect={() => {}}
      />
    )

    await waitFor(() => {
      expect(screen.getByText(/关于实施中小微企业贷款贴息政策的通知/)).toBeInTheDocument()
      expect(screen.getByText(/财政部 财金〔2026〕4号/)).toBeInTheDocument()
      // Use getAllByText since there are multiple "企业贷款" badges
      const enterpriseCategories = screen.getAllByText('企业贷款')
      expect(enterpriseCategories.length).toBeGreaterThan(0)
      expect(screen.getByText('个人贷款')).toBeInTheDocument()
    })
  })

  it('should have default selection', async () => {
    render(
      <PolicyFileSelectorDialog
        open={true}
        onClose={() => {}}
        onSelect={() => {}}
      />
    )

    await waitFor(() => {
      // Check that the default file is selected by checking the radio button state
      const selectedRadio = screen.getByRole('radio', {
        name: /关于实施中小微企业贷款贴息政策的通知/
      })
      expect(selectedRadio).toHaveAttribute('aria-checked', 'true')
    })
  })

  it('should change selection when clicking on file', async () => {
    render(
      <PolicyFileSelectorDialog
        open={true}
        onClose={() => {}}
        onSelect={() => {}}
      />
    )

    await waitFor(() => {
      expect(screen.getByText(/个人贷款管理办法/)).toBeInTheDocument()
    })

    // 点击另一个文件
    fireEvent.click(screen.getByText(/个人贷款管理办法/))

    await waitFor(() => {
      const radio = screen.getByRole('radio', {
        name: /个人贷款管理办法/
      })
      expect(radio).toHaveAttribute('aria-checked', 'true')
    })
  })

  it('should call onSelect with policy ID and file when confirmed', async () => {
    const onSelect = vi.fn()
    render(
      <PolicyFileSelectorDialog
        open={true}
        onClose={() => {}}
        onSelect={onSelect}
      />
    )

    await waitFor(() => {
      expect(screen.getByText('确认上传')).toBeInTheDocument()
    })

    fireEvent.click(screen.getByText('确认上传'))

    expect(onSelect).toHaveBeenCalledWith(
      'policy-sme-subsidy-2026',
      expect.objectContaining({
        id: 'policy-sme-subsidy-2026',
        name: '《关于实施中小微企业贷款贴息政策的通知》.txt'
      })
    )
  })

  it('should call onClose when cancel button clicked', async () => {
    const onClose = vi.fn()
    render(
      <PolicyFileSelectorDialog
        open={true}
        onClose={onClose}
        onSelect={() => {}}
      />
    )

    await waitFor(() => {
      expect(screen.getByText('取消')).toBeInTheDocument()
    })

    fireEvent.click(screen.getByText('取消'))
    expect(onClose).toHaveBeenCalled()
  })

  it('should show hint message', async () => {
    render(
      <PolicyFileSelectorDialog
        open={true}
        onClose={() => {}}
        onSelect={() => {}}
      />
    )

    await waitFor(() => {
      expect(screen.getByText(/AI将自动解析并生成审批规则/)).toBeInTheDocument()
    })
  })
})
