/**
 * Document Preview Component
 *
 * Displays scanned document images with zoom, rotation, and navigation controls.
 * Supports coordinate-based highlighting for OCR fields.
 */

'use client'

import { useState, useEffect, useRef } from 'react'
import Image from 'next/image'
import { PreviewToolbar } from './preview-toolbar'
import { PageNavigation } from './page-navigation'
import { CoordinateHighlight } from './coordinate-highlight'
import { DocumentPreviewProps, ZoomLevel, RotationAngle } from './types'
import { useHighlightStore } from '@/stores/use-highlight-store'
import { useBankFlowData } from '@/hooks/use-bank-flow-data'

const ZOOM_LEVELS: ZoomLevel[] = [50, 75, 100, 125, 150, 200]
const MIN_ZOOM = 50
const MAX_ZOOM = 200
const ZOOM_STEP = 25

const ROTATION_ANGLES: RotationAngle[] = [0, 90, 180, 270]

export function DocumentPreview({
  files,
  currentPage,
  isLoading = false,
  highlight,
  errorPages = new Set(),
  onPageChange,
  onHighlightClear,
}: DocumentPreviewProps) {
  const [zoom, setZoom] = useState<ZoomLevel>(100)
  const [rotation, setRotation] = useState<RotationAngle>(0)
  const containerRef = useRef<HTMLDivElement>(null)
  const imageRefs = useRef<Map<number, HTMLDivElement>>(new Map())

  // Subscribe to highlight store and get bank flow data
  const { activeFieldId, activeFieldPage } = useHighlightStore()
  const bankFlowData = useBankFlowData()

  // Scroll to current page when it changes
  useEffect(() => {
    const imageElement = imageRefs.current.get(currentPage)
    if (imageElement) {
      imageElement.scrollIntoView({
        behavior: 'smooth',
        block: 'center',
      })
    }
  }, [currentPage])

  // Scroll to active field page when it changes
  useEffect(() => {
    if (activeFieldPage !== null && imageRefs.current.has(activeFieldPage)) {
      const imageElement = imageRefs.current.get(activeFieldPage)
      if (imageElement) {
        imageElement.scrollIntoView({
          behavior: 'smooth',
          block: 'center',
        })
      }
    }
  }, [activeFieldPage])

  // Handle keyboard navigation
  useEffect(() => {
    const handleKeyDown = (e: KeyboardEvent) => {
      if (!containerRef.current?.contains(document.activeElement)) {
        return
      }

      switch (e.key) {
        case 'ArrowRight':
          if (currentPage < files.length && onPageChange) {
            onPageChange(currentPage + 1)
          }
          break
        case 'ArrowLeft':
          if (currentPage > 1 && onPageChange) {
            onPageChange(currentPage - 1)
          }
          break
        case '+':
        case '=':
          handleZoomIn()
          break
        case '-':
        case '_':
          handleZoomOut()
          break
      }
    }

    window.addEventListener('keydown', handleKeyDown)
    return () => window.removeEventListener('keydown', handleKeyDown)
  }, [currentPage, files.length, onPageChange, zoom])

  const handleZoomIn = () => {
    const currentIndex = ZOOM_LEVELS.indexOf(zoom)
    if (currentIndex < ZOOM_LEVELS.length - 1) {
      setZoom(ZOOM_LEVELS[currentIndex + 1])
    }
  }

  const handleZoomOut = () => {
    const currentIndex = ZOOM_LEVELS.indexOf(zoom)
    if (currentIndex > 0) {
      setZoom(ZOOM_LEVELS[currentIndex - 1])
    }
  }

  const handleFit = () => {
    setZoom(100)
  }

  const handleRotate = () => {
    const currentIndex = ROTATION_ANGLES.indexOf(rotation)
    const nextIndex = (currentIndex + 1) % ROTATION_ANGLES.length
    setRotation(ROTATION_ANGLES[nextIndex])
  }

  const handlePrevious = () => {
    if (currentPage > 1 && onPageChange) {
      onPageChange(currentPage - 1)
    }
  }

  const handleNext = () => {
    if (currentPage < files.length && onPageChange) {
      onPageChange(currentPage + 1)
    }
  }

  const handleContainerClick = (e: React.MouseEvent) => {
    // Clear highlight when clicking on container (not on highlight)
    if (e.target === e.currentTarget && onHighlightClear) {
      onHighlightClear()
    }
  }

  // Render SVG highlight overlay for active field
  const renderHighlight = (pageNumber: number) => {
    if (!activeFieldId || activeFieldPage !== pageNumber) {
      return null
    }

    // Get field data from bank flow parsed data
    const fieldData = (bankFlowData.fieldsById as Record<string, any>)[activeFieldId]
    if (!fieldData) return null

    // Find data for current page
    const pageData = Array.isArray(fieldData)
      ? fieldData.find((f: any) => f.page === pageNumber)
      : fieldData.page === pageNumber ? fieldData : null

    if (!pageData) return null

    const bbox = pageData.bbox as [number, number, number, number]
    const imgWidth = bankFlowData.imageDimensions?.width ?? 1280
    const imgHeight = bankFlowData.imageDimensions?.height ?? 1720

    // Note: We use the original coordinates from the data
    // The actual scaling is handled by the image container
    const x = bbox[0]
    const y = bbox[1]
    const width = bbox[2] - bbox[0]
    const height = bbox[3] - bbox[1]

    return (
      <svg
        className="absolute top-0 left-0 w-full h-full pointer-events-none z-30"
        viewBox={`0 0 ${imgWidth} ${imgHeight}`}
        preserveAspectRatio="none"
      >
        <rect
          data-testid="highlight-rect"
          x={x}
          y={y}
          width={width}
          height={height}
          fill="rgba(239, 68, 68, 0.2)"
          stroke="#ef4444"
          strokeWidth="2"
        />
      </svg>
    )
  }

  const canZoomIn = zoom < MAX_ZOOM
  const canZoomOut = zoom > MIN_ZOOM

  // Loading state
  if (isLoading) {
    return (
      <div
        className="flex flex-col h-full"
        role="region"
        aria-label="源文档预览"
      >
        <PreviewToolbar
          zoom={zoom}
          onZoomIn={handleZoomIn}
          onZoomOut={handleZoomOut}
          onFit={handleFit}
          onRotate={handleRotate}
          canZoomIn={canZoomIn}
          canZoomOut={canZoomOut}
        />
        <div className="flex-1 flex items-center justify-center bg-gray-100">
          <div data-testid="loading-skeleton" className="space-y-4">
            <div className="h-[600px] w-[450px] bg-gray-200 animate-pulse rounded-lg" />
          </div>
        </div>
      </div>
    )
  }

  // Empty state
  if (files.length === 0) {
    return (
      <div
        className="flex flex-col h-full"
        role="region"
        aria-label="源文档预览"
      >
        <PreviewToolbar
          zoom={zoom}
          onZoomIn={handleZoomIn}
          onZoomOut={handleZoomOut}
          onFit={handleFit}
          onRotate={handleRotate}
          canZoomIn={canZoomIn}
          canZoomOut={canZoomOut}
        />
        <div className="flex-1 flex items-center justify-center bg-gray-100">
          <div className="text-center text-gray-500">
            <p className="text-lg font-medium">暂无文档</p>
            <p className="text-sm mt-2">请先上传文档材料</p>
          </div>
        </div>
      </div>
    )
  }

  return (
    <div
      ref={containerRef}
      className="flex flex-col h-full bg-white"
      role="region"
      aria-label="源文档预览"
      tabIndex={0}
      onClick={handleContainerClick}
    >
      {/* Toolbar */}
      <PreviewToolbar
        zoom={zoom}
        onZoomIn={handleZoomIn}
        onZoomOut={handleZoomOut}
        onFit={handleFit}
        onRotate={handleRotate}
        canZoomIn={canZoomIn}
        canZoomOut={canZoomOut}
      />

      {/* Image Display - flex-1 to take remaining space */}
      <div className="flex-1 overflow-auto bg-gray-50">
        <div className="p-4 space-y-6">
          {files.map((file) => {
            const hasError = errorPages.has(file.pageNumber)
            return (
            <div
              key={file.id}
              ref={(el) => {
                if (el) {
                  imageRefs.current.set(file.pageNumber, el)
                } else {
                  imageRefs.current.delete(file.pageNumber)
                }
              }}
              data-page={file.pageNumber}
              data-testid={`bank-flow-page-${file.pageNumber}`}
              className={`relative bg-white shadow-lg mx-auto ${
                highlight?.pageNumber === file.pageNumber ? 'border-2 border-red-500' : ''
              } ${
                hasError ? 'border-[3px] border-orange-500' : ''
              }`}
              style={{
                width: 'fit-content',
              }}
            >
              {/* Page Label */}
              <div
                className="absolute top-0 left-0 bg-black/50 text-white px-3 py-1 text-sm z-10"
                data-testid={`page-title-${file.pageNumber}`}
              >
                第 {file.pageNumber} 页
              </div>

              {/* Error Overlay */}
              {hasError && (
                <div
                  data-testid="error-overlay"
                  className="absolute inset-0 bg-orange-500/10 pointer-events-none z-20 flex items-center justify-center"
                >
                  <div className="bg-orange-500 text-white px-4 py-2 rounded-lg shadow-lg text-sm font-medium text-center">
                    <div>⚠️ 周期完整性不通过</div>
                  </div>
                </div>
              )}

              {/* Image Container with Transform */}
              <div
                data-testid="image-container"
                className="relative overflow-hidden"
                style={{
                  transform: `scale(${zoom / 100}) rotate(${rotation}deg)`,
                  transformOrigin: 'center center',
                  transition: 'transform 0.2s ease-out',
                }}
              >
                <Image
                  src={file.url}
                  alt={`第 ${file.pageNumber} 页`}
                  width={800}
                  height={1000}
                  className="w-auto h-auto max-w-full"
                  data-testid={`bank-flow-image-${file.pageNumber}`}
                  onError={(e) => {
                    const target = e.target as HTMLImageElement
                    target.alt = '图片加载失败'
                    target.src = '/placeholder-error.png'
                  }}
                />

                {/* SVG Highlight Overlay (from Zustand store) */}
                {renderHighlight(file.pageNumber)}

                {/* Coordinate Highlight Overlay (legacy prop-based) */}
                {highlight?.pageNumber === file.pageNumber && (
                  <CoordinateHighlight
                    coordinates={highlight.coordinates}
                    onClick={onHighlightClear}
                  />
                )}
              </div>
            </div>
          )})}
        </div>
      </div>

      {/* Page Navigation */}
      <PageNavigation
        currentPage={currentPage}
        totalPages={files.length}
        onPrevious={handlePrevious}
        onNext={handleNext}
      />
    </div>
  )
}
