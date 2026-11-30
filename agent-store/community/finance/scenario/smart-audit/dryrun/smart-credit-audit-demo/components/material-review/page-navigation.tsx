/**
 * Page Navigation Component
 *
 * Navigation controls for multi-page documents
 */

import { ChevronLeft, ChevronRight } from 'lucide-react'
import { Button } from '@/components/ui/button'

interface PageNavigationProps {
  currentPage: number
  totalPages: number
  onPrevious: () => void
  onNext: () => void
}

export function PageNavigation({
  currentPage,
  totalPages,
  onPrevious,
  onNext,
}: PageNavigationProps) {
  const canGoPrevious = currentPage > 1
  const canGoNext = currentPage < totalPages

  return (
    <div className="flex items-center justify-center gap-4 px-6 py-3 border-t bg-white">
      <Button
        variant="outline"
        size="sm"
        onClick={onPrevious}
        disabled={!canGoPrevious}
        aria-label="上一页"
      >
        <ChevronLeft className="h-4 w-4" />
        上一页
      </Button>

      <div className="text-sm font-medium min-w-[120px] text-center">
        第 {currentPage} 页 / 共 {totalPages} 页
      </div>

      <Button
        variant="outline"
        size="sm"
        onClick={onNext}
        disabled={!canGoNext}
        aria-label="下一页"
      >
        下一页
        <ChevronRight className="h-4 w-4" />
      </Button>
    </div>
  )
}
