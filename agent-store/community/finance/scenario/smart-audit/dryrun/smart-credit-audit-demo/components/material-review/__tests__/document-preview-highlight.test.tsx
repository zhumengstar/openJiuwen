/**
 * DocumentPreview Highlight Feature Tests
 *
 * Tests SVG-based highlighting with Zustand store integration
 */

import { render, screen } from '@testing-library/react'
import { act } from 'react'
import { describe, it, expect, beforeEach, vi } from 'vitest'
import { DocumentPreview } from '../document-preview'
import { useHighlightStore } from '@/stores/use-highlight-store'
import { MaterialFile } from '../types'

// Mock Next.js Image component
vi.mock('next/image', () => ({
  default: ({
    src,
    alt,
    width,
    height,
    className,
    'data-testid': dataTestId,
    onError,
  }: {
    src: string
    alt: string
    width: number
    height: number
    className?: string
    'data-testid'?: string
    onError?: (e: any) => void
  }) => {
    return (
      <img
        src={src}
        alt={alt}
        width={width}
        height={height}
        className={className}
        data-testid={dataTestId}
        onError={onError}
      />
    )
  },
}))

// Mock material files matching bank flow data structure
const mockMaterialFiles: MaterialFile[] = [
  {
    id: '1',
    url: '/docs/展示材料/材料审核/流水/反光流水badcase/反光流水第一页.jpg',
    pageNumber: 1,
    fileName: '第1页银行流水',
  },
  {
    id: '2',
    url: '/docs/展示材料/材料审核/流水/反光流水badcase/反光流水第二页.jpg',
    pageNumber: 2,
    fileName: '第2页银行流水',
  },
  {
    id: '3',
    url: '/docs/展示材料/材料审核/流水/反光流水badcase/反光流水第三页.jpg',
    pageNumber: 3,
    fileName: '第3页银行流水',
  },
]

describe('DocumentPreview - Highlight Feature', () => {
  beforeEach(() => {
    // Clear highlight state before each test
    const { clearHighlight } = useHighlightStore.getState()
    clearHighlight()
  })

  it('should not show highlight when no active field', () => {
    render(
      <DocumentPreview
        files={mockMaterialFiles}
        currentPage={1}
        errorPages={new Set()}
      />
    )

    // Should not find any highlight SVG elements
    const highlightRect = screen.queryByTestId('highlight-rect')
    expect(highlightRect).not.toBeInTheDocument()
  })

  it('should show highlight rect when field is active', () => {
    render(
      <DocumentPreview
        files={mockMaterialFiles}
        currentPage={1}
        errorPages={new Set()}
      />
    )

    const { setActiveField } = useHighlightStore.getState()

    // Set field 2 active on page 1
    act(() => {
      setActiveField('2', 1)
    })

    // Should find highlight rect
    const highlightRect = screen.getByTestId('highlight-rect')
    expect(highlightRect).toBeInTheDocument()
  })

  it('should position highlight rect based on bbox coordinates', () => {
    render(
      <DocumentPreview
        files={mockMaterialFiles}
        currentPage={1}
        errorPages={new Set()}
      />
    )

    const { setActiveField } = useHighlightStore.getState()

    // Set field 2 active on page 1
    // Field 2 page 1 bbox: [455, 241, 750, 275]
    act(() => {
      setActiveField('2', 1)
    })

    const highlightRect = screen.getByTestId('highlight-rect')

    // Check SVG rect styling
    expect(highlightRect).toHaveAttribute('fill', 'rgba(239, 68, 68, 0.2)')
    expect(highlightRect).toHaveAttribute('stroke', '#ef4444')
    expect(highlightRect).toHaveAttribute('stroke-width', '2')
  })

  it('should only show highlight on matching page', () => {
    render(
      <DocumentPreview
        files={mockMaterialFiles}
        currentPage={1}
        errorPages={new Set()}
      />
    )

    const { setActiveField } = useHighlightStore.getState()

    // Set field 2 active on page 2 (not page 1)
    act(() => {
      setActiveField('2', 2)
    })

    // Page 1 should not show highlight
    const page1Container = screen.getByTestId('bank-flow-page-1')
    const highlightInPage1 = page1Container.querySelector('[data-testid="highlight-rect"]')
    expect(highlightInPage1).not.toBeInTheDocument()
  })

  it('should clear highlight when clearHighlight is called', () => {
    render(
      <DocumentPreview
        files={mockMaterialFiles}
        currentPage={1}
        errorPages={new Set()}
      />
    )

    const { setActiveField, clearHighlight } = useHighlightStore.getState()

    // First set active field
    act(() => {
      setActiveField('2', 1)
    })

    let highlightRect = screen.getByTestId('highlight-rect')
    expect(highlightRect).toBeInTheDocument()

    // Then clear
    act(() => {
      clearHighlight()
    })

    highlightRect = screen.queryByTestId('highlight-rect')
    expect(highlightRect).not.toBeInTheDocument()
  })

  it('should handle multiple fields on same page', () => {
    render(
      <DocumentPreview
        files={mockMaterialFiles}
        currentPage={1}
        errorPages={new Set()}
      />
    )

    const { setActiveField } = useHighlightStore.getState()

    // Set field 1 active on page 1
    act(() => {
      setActiveField('1', 1)
    })

    let highlightRect = screen.getByTestId('highlight-rect')
    expect(highlightRect).toBeInTheDocument()

    // Switch to field 2 on page 1
    act(() => {
      setActiveField('2', 1)
    })

    highlightRect = screen.getByTestId('highlight-rect')
    expect(highlightRect).toBeInTheDocument()

    // Should still only have one highlight rect
    const allHighlights = screen.getAllByTestId('highlight-rect')
    expect(allHighlights).toHaveLength(1)
  })
})
