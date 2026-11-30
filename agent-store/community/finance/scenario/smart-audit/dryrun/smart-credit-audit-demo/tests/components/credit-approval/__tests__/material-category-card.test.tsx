/**
 * Material Category Card Component Tests
 *
 * Test Strategy:
 * 1. Display category name and passed count (2/2 通过)
 * 2. Display reviewer name (RFV)
 * 3. Display passed icon (✅) for each material
 * 4. Display material name, time, summary
 * 5. Apply min width (min-w-[240px])
 * 6. Apply correct background color (bg-gray-50)
 */

import { describe, it, expect } from 'vitest'
import { render, screen } from '@testing-library/react'
import { MaterialCategoryCard } from '@/components/credit-approval/material-category-card'
import type { MaterialCategorySummary } from '@/types/credit-approval'

describe('MaterialCategoryCard', () => {
  const mockCategory: MaterialCategorySummary = {
    category: '基础身份类',
    totalCount: 2,
    passedCount: 2,
    reviewer: 'RFV',
    materials: [
      {
        category: '基础身份类',
        materialName: '身份证',
        status: '通过',
        reviewTime: '2026-01-28 10:15',
        reviewer: 'RFV',
        summary: '姓名、证件号与申请表一致'
      },
      {
        category: '基础身份类',
        materialName: '人脸核验',
        status: '通过',
        reviewTime: '2026-01-28 10:16',
        reviewer: 'RFV',
        summary: '活体检测通过，相似度98.5%'
      }
    ]
  }

  it('should display category name and passed count', () => {
    render(<MaterialCategoryCard category={mockCategory} />)

    expect(screen.getByText(/基础身份类/)).toBeInTheDocument()
    expect(screen.getByText(/2\/2 通过/)).toBeInTheDocument()
  })

  it('should display reviewer name', () => {
    render(<MaterialCategoryCard category={mockCategory} />)

    expect(screen.getByText(/审核人:RFV/)).toBeInTheDocument()
  })

  it('should display passed icon for each material', () => {
    const { container } = render(<MaterialCategoryCard category={mockCategory} />)

    // Check for ✅ icons (one for each material)
    const icons = container.querySelectorAll('.text-green-500')
    expect(icons.length).toBe(2)
  })

  it('should display material name, time, and summary', () => {
    render(<MaterialCategoryCard category={mockCategory} />)

    // Material 1
    expect(screen.getByText('身份证')).toBeInTheDocument()
    expect(screen.getByText(/01-28 10:15/)).toBeInTheDocument()
    expect(screen.getByText(/姓名、证件号与申请表一致/)).toBeInTheDocument()

    // Material 2
    expect(screen.getByText('人脸核验')).toBeInTheDocument()
    expect(screen.getByText(/01-28 10:16/)).toBeInTheDocument()
    expect(screen.getByText(/活体检测通过/)).toBeInTheDocument()
  })

  it('should have minimum width class', () => {
    const { container } = render(<MaterialCategoryCard category={mockCategory} />)

    const card = container.firstChild as HTMLElement
    expect(card.className).toContain('min-w-[240px]')
  })

  it('should have correct background color', () => {
    const { container } = render(<MaterialCategoryCard category={mockCategory} />)

    const card = container.firstChild as HTMLElement
    expect(card.className).toContain('bg-gray-50')
  })

  it('should handle category with different material counts', () => {
    const categoryWithMore: MaterialCategorySummary = {
      category: '还款能力类',
      totalCount: 3,
      passedCount: 3,
      reviewer: 'RFV',
      materials: [
        {
          category: '还款能力类',
          materialName: '银行流水',
          status: '通过',
          reviewTime: '2026-01-28 11:35',
          reviewer: 'RFV',
          summary: '3页完整，流水解析成功'
        },
        {
          category: '还款能力类',
          materialName: '社保公积金',
          status: '通过',
          reviewTime: '2026-01-28 10:20',
          reviewer: 'RFV',
          summary: '近12个月连续缴纳'
        },
        {
          category: '还款能力类',
          materialName: '个税申报',
          status: '通过',
          reviewTime: '2026-01-28 10:22',
          reviewer: 'RFV',
          summary: '2024年度完税记录完整'
        }
      ]
    }

    render(<MaterialCategoryCard category={categoryWithMore} />)

    expect(screen.getByText(/还款能力类/)).toBeInTheDocument()
    expect(screen.getByText(/3\/3 通过/)).toBeInTheDocument()
    expect(screen.getByText('银行流水')).toBeInTheDocument()
    expect(screen.getByText('社保公积金')).toBeInTheDocument()
    expect(screen.getByText('个税申报')).toBeInTheDocument()
  })
})
