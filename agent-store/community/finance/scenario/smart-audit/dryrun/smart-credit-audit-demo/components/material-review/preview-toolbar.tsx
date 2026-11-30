/**
 * Preview Toolbar Component
 *
 * Toolbar with zoom, rotate, and fit controls for document preview
 */

import { ZoomIn, ZoomOut, RotateCw, Maximize2 } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { ZoomLevel } from './types'

interface PreviewToolbarProps {
  zoom: ZoomLevel
  onZoomIn: () => void
  onZoomOut: () => void
  onFit: () => void
  onRotate: () => void
  canZoomIn: boolean
  canZoomOut: boolean
}

export function PreviewToolbar({
  zoom,
  onZoomIn,
  onZoomOut,
  onFit,
  onRotate,
  canZoomIn,
  canZoomOut,
}: PreviewToolbarProps) {
  return (
    <div className="flex items-center gap-2 px-6 pt-4 pb-3 border-b bg-white" data-testid="preview-toolbar">
      <Button
        variant="outline"
        size="sm"
        onClick={onZoomIn}
        disabled={!canZoomIn}
        aria-label="放大"
        title="放大 (+)"
        data-testid="zoom-in-btn"
      >
        <ZoomIn className="h-4 w-4" />
      </Button>

      <Button
        variant="outline"
        size="sm"
        onClick={onZoomOut}
        disabled={!canZoomOut}
        aria-label="缩小"
        title="缩小 (-)"
        data-testid="zoom-out-btn"
      >
        <ZoomOut className="h-4 w-4" />
      </Button>

      <div className="px-2 text-sm font-medium min-w-[60px] text-center" data-testid="zoom-percentage">
        {zoom}%
      </div>

      <Button
        variant="outline"
        size="sm"
        onClick={onFit}
        aria-label="适应窗口"
        title="适应窗口"
        data-testid="fullscreen-btn"
      >
        <Maximize2 className="h-4 w-4" />
      </Button>

      <Button
        variant="outline"
        size="sm"
        onClick={onRotate}
        aria-label="旋转"
        title="旋转 90°"
        data-testid="rotate-btn"
      >
        <RotateCw className="h-4 w-4" />
      </Button>
    </div>
  )
}
