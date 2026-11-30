/**
 * Material Summary Component Integration Tests
 *
 * Test Strategy:
 * 1. Display title and review summary info
 * 2. Render all category cards
 * 3. Display responsive grid layout
 * 4. Show correct reviewer and completion time
 * 5. Show total passed materials count
 */

import { describe, it, expect } from 'vitest'
import { render, screen } from '@testing-library/react'
import { MaterialSummary } from '@/components/credit-approval/material-summary'
import type { MaterialReviewSummary } from '@/types/credit-approval'

describe('MaterialSummary', () => {
  const mockData: MaterialReviewSummary = {
    reviewer: 'RFV',
    reviewCompletedTime: '2026-01-28 11:40',
    totalMaterials: 8,
    passedMaterials: 8,
    categories: [
      {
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
      },
      {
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
    ]
  }

  it('should display title', () => {
    render(<MaterialSummary data={mockData} />)

    expect(screen.getByText(/材料审核汇总/)).toBeInTheDocument()
  })

  it('should display reviewer name', () => {
    render(<MaterialSummary data={mockData} />)

    expect(screen.getByText(/审核人员:RFV/)).toBeInTheDocument()
  })

  it('should display review completion time', () => {
    render(<MaterialSummary data={mockData} />)

    expect(screen.getByText(/2026-01-28 11:40/)).toBeInTheDocument()
  })

  it('should display total passed materials count', () => {
    render(<MaterialSummary data={mockData} />)

    expect(screen.getByText(/全部通过 8\/8/)).toBeInTheDocument()
  })

  it('should render all category cards', () => {
    render(<MaterialSummary data={mockData} />)

    expect(screen.getByText(/基础身份类/)).toBeInTheDocument()
    expect(screen.getByText(/还款能力类/)).toBeInTheDocument()
  })

  it('should have responsive grid layout classes', () => {
    const { container } = render(<MaterialSummary data={mockData} />)

    const grid = container.querySelector('.grid')
    expect(grid?.className).toContain('grid-cols-1')
    expect(grid?.className).toContain('md:grid-cols-2')
    expect(grid?.className).toContain('lg:grid-cols-4')
  })

  it('should render MaterialCategoryCard components', () => {
    const { container } = render(<MaterialSummary data={mockData} />)

    // Check that category cards are rendered (they have bg-gray-50 class)
    const categoryCards = container.querySelectorAll('.bg-gray-50')
    expect(categoryCards.length).toBe(2) // 2 categories
  })

  it('should display all materials from all categories', () => {
    render(<MaterialSummary data={mockData} />)

    // Category 1 materials
    expect(screen.getByText('身份证')).toBeInTheDocument()
    expect(screen.getByText('人脸核验')).toBeInTheDocument()

    // Category 2 materials
    expect(screen.getByText('银行流水')).toBeInTheDocument()
    expect(screen.getByText('社保公积金')).toBeInTheDocument()
    expect(screen.getByText('个税申报')).toBeInTheDocument()
  })
})
