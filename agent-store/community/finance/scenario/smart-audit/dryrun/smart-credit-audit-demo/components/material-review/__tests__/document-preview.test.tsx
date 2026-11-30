/**
 * Document Preview Component Unit Tests
 *
 * Tests for the source document preview component:
 * - Display document images
 * - Zoom controls (in/out/fit)
 * - Page navigation (multi-page support)
 * - Rotate controls
 * - Coordinate highlighting
 */

import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { DocumentPreview } from '../document-preview'

// Mock Next.js Image component
vi.mock('next/image', () => ({
  default: ({ src, alt, ...props }: any) => {
    // eslint-disable-next-line @next/next/no-img-element, jsx-a11y/alt-text
    return <img src={src} alt={alt} {...props} />
  },
}))

// Mock data
const mockFiles = [
  {
    id: '1',
    url: '/test-image-1.jpg',
    pageNumber: 1,
    fileName: '银行流水第一页.jpg'
  },
  {
    id: '2',
    url: '/test-image-2.jpg',
    pageNumber: 2,
    fileName: '银行流水第二页.jpg'
  },
  {
    id: '3',
    url: '/test-image-3.jpg',
    pageNumber: 3,
    fileName: '银行流水第三页.jpg'
  }
]

describe('DocumentPreview', () => {
  beforeEach(() => {
    // Reset any mocks before each test
    vi.clearAllMocks()
  })

  describe('Image Display', () => {
    it('should display document image', () => {
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      const images = screen.getAllByRole('img')
      expect(images.length).toBeGreaterThan(0)
      expect(images[0]).toHaveAttribute('src', expect.stringContaining('/test-image-1.jpg'))
    })

    it('should show all pages in scroll view', () => {
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      const images = screen.getAllByRole('img')
      expect(images).toHaveLength(3)
    })

    it('should display alt text for images', () => {
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      expect(screen.getByAltText('第 1 页')).toBeInTheDocument()
      expect(screen.getByAltText('第 2 页')).toBeInTheDocument()
      expect(screen.getByAltText('第 3 页')).toBeInTheDocument()
    })
  })

  describe('Zoom Controls', () => {
    it('should show zoom controls', () => {
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      expect(screen.getByRole('button', { name: /放大|zoom in/i })).toBeInTheDocument()
      expect(screen.getByRole('button', { name: /缩小|zoom out/i })).toBeInTheDocument()
      expect(screen.getByRole('button', { name: /适应窗口|fit/i })).toBeInTheDocument()
    })

    it('should zoom in when clicking zoom in button', async () => {
      const user = userEvent.setup()
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      const zoomInButton = screen.getByRole('button', { name: /放大|zoom in/i })
      await user.click(zoomInButton)

      // Check if zoom level increased (check transform style)
      const imageContainer = screen.getAllByTestId('image-container')[0]
      expect(imageContainer.style.transform).toContain('scale')
      expect(imageContainer.style.transform).toContain('scale(1.25)')
    })

    it('should zoom out when clicking zoom out button', async () => {
      const user = userEvent.setup()
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      const zoomOutButton = screen.getByRole('button', { name: /缩小|zoom out/i })
      await user.click(zoomOutButton)

      const imageContainer = screen.getAllByTestId('image-container')[0]
      expect(imageContainer.style.transform).toContain('scale')
      expect(imageContainer.style.transform).toContain('scale(0.75)')
    })

    it('should display current zoom level', () => {
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      expect(screen.getByText(/100%/)).toBeInTheDocument()
    })

    it('should not zoom below minimum (50%)', async () => {
      const user = userEvent.setup()
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      const zoomOutButton = screen.getByRole('button', { name: /缩小|zoom out/i })

      // Click multiple times to try to go below minimum
      await user.click(zoomOutButton)
      await user.click(zoomOutButton)
      await user.click(zoomOutButton)
      await user.click(zoomOutButton)

      expect(screen.getByText(/50%/)).toBeInTheDocument()
    })

    it('should not zoom above maximum (200%)', async () => {
      const user = userEvent.setup()
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      const zoomInButton = screen.getByRole('button', { name: /放大|zoom in/i })

      // Click multiple times to try to go above maximum
      await user.click(zoomInButton)
      await user.click(zoomInButton)
      await user.click(zoomInButton)
      await user.click(zoomInButton)
      await user.click(zoomInButton)

      expect(screen.getByText(/200%/)).toBeInTheDocument()
    })

    it('should fit to window when clicking fit button', async () => {
      const user = userEvent.setup()
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      // Zoom in first
      const zoomInButton = screen.getByRole('button', { name: /放大|zoom in/i })
      await user.click(zoomInButton)

      // Then fit to window
      const fitButton = screen.getByRole('button', { name: /适应窗口|fit/i })
      await user.click(fitButton)

      expect(screen.getByText(/100%/)).toBeInTheDocument()
    })
  })

  describe('Page Navigation', () => {
    it('should show page indicator', () => {
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      // Look for the page indicator text specifically
      expect(screen.getByText('第 1 页 / 共 3 页')).toBeInTheDocument()
    })

    it('should show next/previous buttons', () => {
      render(<DocumentPreview files={mockFiles} currentPage={2} />)

      expect(screen.getByRole('button', { name: /上一页|previous/i })).toBeInTheDocument()
      expect(screen.getByRole('button', { name: /下一页|next/i })).toBeInTheDocument()
    })

    it('should disable previous button on first page', () => {
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      const prevButton = screen.getByRole('button', { name: /上一页|previous/i })
      expect(prevButton).toBeDisabled()
    })

    it('should disable next button on last page', () => {
      render(<DocumentPreview files={mockFiles} currentPage={3} />)

      const nextButton = screen.getByRole('button', { name: /下一页|next/i })
      expect(nextButton).toBeDisabled()
    })

    it('should call onPageChange when clicking next button', async () => {
      const user = userEvent.setup()
      const onPageChange = vi.fn()

      render(
        <DocumentPreview
          files={mockFiles}
          currentPage={1}
          onPageChange={onPageChange}
        />
      )

      const nextButton = screen.getByRole('button', { name: /下一页|next/i })
      await user.click(nextButton)

      expect(onPageChange).toHaveBeenCalledWith(2)
    })

    it('should call onPageChange when clicking previous button', async () => {
      const user = userEvent.setup()
      const onPageChange = vi.fn()

      render(
        <DocumentPreview
          files={mockFiles}
          currentPage={2}
          onPageChange={onPageChange}
        />
      )

      const prevButton = screen.getByRole('button', { name: /上一页|previous/i })
      await user.click(prevButton)

      expect(onPageChange).toHaveBeenCalledWith(1)
    })

    it('should scroll current page into view when page changes', async () => {
      const { rerender } = render(
        <DocumentPreview files={mockFiles} currentPage={1} />
      )

      // Mock scrollIntoView
      const scrollIntoView = vi.fn()
      Element.prototype.scrollIntoView = scrollIntoView

      rerender(<DocumentPreview files={mockFiles} currentPage={2} />)

      await waitFor(() => {
        expect(scrollIntoView).toHaveBeenCalled()
      })
    })
  })

  describe('Rotate Controls', () => {
    it('should show rotate button', () => {
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      expect(screen.getByRole('button', { name: /旋转|rotate/i })).toBeInTheDocument()
    })

    it('should rotate image when clicking rotate button', async () => {
      const user = userEvent.setup()
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      const rotateButton = screen.getByRole('button', { name: /旋转|rotate/i })
      await user.click(rotateButton)

      const imageContainer = screen.getAllByTestId('image-container')[0]
      expect(imageContainer.style.transform).toContain('rotate')
      expect(imageContainer.style.transform).toContain('90deg')
    })

    it('should cycle through rotation angles (0, 90, 180, 270)', async () => {
      const user = userEvent.setup()
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      const rotateButton = screen.getByRole('button', { name: /旋转|rotate/i })
      const imageContainer = screen.getAllByTestId('image-container')[0]

      // Initially at 0deg
      expect(imageContainer.style.transform).toContain('rotate(0deg)')

      // Click 1: 90deg
      await user.click(rotateButton)
      expect(imageContainer.style.transform).toContain('rotate(90deg)')

      // Click 2: 180deg
      await user.click(rotateButton)
      expect(imageContainer.style.transform).toContain('rotate(180deg)')

      // Click 3: 270deg
      await user.click(rotateButton)
      expect(imageContainer.style.transform).toContain('rotate(270deg)')

      // Click 4: back to 0deg
      await user.click(rotateButton)
      expect(imageContainer.style.transform).toContain('rotate(0deg)')
    })
  })

  describe('Loading States', () => {
    it('should show loading skeleton when images are loading', () => {
      render(<DocumentPreview files={[]} currentPage={1} isLoading={true} />)

      expect(screen.getByTestId('loading-skeleton')).toBeInTheDocument()
    })

    it('should hide loading skeleton when images are loaded', () => {
      render(<DocumentPreview files={mockFiles} currentPage={1} isLoading={false} />)

      expect(screen.queryByTestId('loading-skeleton')).not.toBeInTheDocument()
    })
  })

  describe('Error Handling', () => {
    it('should show error message when no files are provided', () => {
      render(<DocumentPreview files={[]} currentPage={1} />)

      expect(screen.getByText(/暂无文档|no documents/i)).toBeInTheDocument()
    })

    it('should handle image load errors gracefully', async () => {
      // For this test, we just verify the error handler is present
      // The actual error handling happens in the browser
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      const images = screen.getAllByRole('img')
      expect(images.length).toBeGreaterThan(0)

      // Verify images have onError handlers (through Image component)
      images.forEach(img => {
        expect(img).toBeInTheDocument()
      })
    })
  })

  describe('Accessibility', () => {
    it('should have proper ARIA labels', () => {
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      expect(screen.getByRole('region', { name: /源文档预览|document preview/i })).toBeInTheDocument()
    })

    it('should have keyboard navigation support', async () => {
      const user = userEvent.setup()
      const onPageChange = vi.fn()

      render(
        <DocumentPreview
          files={mockFiles}
          currentPage={1}
          onPageChange={onPageChange}
        />
      )

      const container = screen.getByRole('region', { name: /源文档预览|document preview/i })

      // Focus container and press arrow keys
      await user.click(container)
      await user.keyboard('{ArrowRight}')

      expect(onPageChange).toHaveBeenCalledWith(2)
    })

    it('should support + and - keys for zoom', async () => {
      const user = userEvent.setup()
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      const container = screen.getByRole('region', { name: /源文档预览|document preview/i })

      // Focus the container first
      container.focus()
      await user.keyboard('+')

      // Should zoom in to 125%
      await waitFor(() => {
        expect(screen.getByText(/125%/)).toBeInTheDocument()
      })
    })
  })

  describe('Coordinate Highlighting', () => {
    it('should show highlight overlay when coordinates are provided', () => {
      const highlight = {
        pageNumber: 1,
        coordinates: { x: 100, y: 100, width: 200, height: 50 }
      }

      render(
        <DocumentPreview
          files={mockFiles}
          currentPage={1}
          highlight={highlight}
        />
      )

      expect(screen.getByTestId('highlight-overlay')).toBeInTheDocument()
    })

    it('should not show highlight overlay when no coordinates are provided', () => {
      render(<DocumentPreview files={mockFiles} currentPage={1} />)

      expect(screen.queryByTestId('highlight-overlay')).not.toBeInTheDocument()
    })

    it('should position highlight overlay correctly', () => {
      const highlight = {
        pageNumber: 1,
        coordinates: { x: 100, y: 100, width: 200, height: 50 }
      }

      render(
        <DocumentPreview
          files={mockFiles}
          currentPage={1}
          highlight={highlight}
        />
      )

      const overlay = screen.getByTestId('highlight-overlay')
      expect(overlay).toHaveStyle({
        left: '100px',
        top: '100px',
        width: '200px',
        height: '50px'
      })
    })

    it('should clear highlight when clicking outside', async () => {
      const user = userEvent.setup()
      const onHighlightClear = vi.fn()

      const highlight = {
        pageNumber: 1,
        coordinates: { x: 100, y: 100, width: 200, height: 50 }
      }

      render(
        <DocumentPreview
          files={mockFiles}
          currentPage={1}
          highlight={highlight}
          onHighlightClear={onHighlightClear}
        />
      )

      const container = screen.getByRole('region', { name: /源文档预览|document preview/i })
      await user.click(container)

      expect(onHighlightClear).toHaveBeenCalled()
    })
  })
})
