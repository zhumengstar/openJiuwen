/**
 * Page Image Component
 *
 * Displays a single page of a document with optional error highlighting
 */

'use client'

import Image from 'next/image'

interface PageImageProps {
  pageNumber: number
  url: string
  hasError?: boolean
  zoom?: number
  rotation?: number
  children?: React.ReactNode
}

export function PageImage({
  pageNumber,
  url,
  hasError = false,
  zoom = 100,
  rotation = 0,
  children,
}: PageImageProps) {
  return (
    <div
      data-page={pageNumber}
      data-testid={`bank-flow-page-${pageNumber}`}
      className={`relative bg-white shadow-lg mx-auto ${
        hasError ? 'border-[3px] border-orange-500' : ''
      }`}
      style={{ width: 'fit-content' }}
    >
      {/* Page Label */}
      <div
        className="absolute top-0 left-0 bg-black/50 text-white px-3 py-1 text-sm z-10"
        data-testid={`page-title-${pageNumber}`}
      >
        第 {pageNumber} 页
      </div>

      {/* Error Overlay */}
      {hasError && (
        <div
          data-testid="error-overlay"
          className="absolute inset-0 bg-orange-500/10 pointer-events-none z-20 flex items-center justify-center"
        >
          <div className="bg-orange-500 text-white px-4 py-2 rounded-lg shadow-lg text-sm font-medium">
            <div>⚠️ 图像完整性不通过</div>
            <div className="text-xs mt-1">反光区域</div>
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
          src={url}
          alt={`第 ${pageNumber} 页`}
          width={800}
          height={1000}
          className="w-auto h-auto max-w-full"
          data-testid={`bank-flow-image-${pageNumber}`}
          onError={(e) => {
            const target = e.target as HTMLImageElement
            target.alt = '图片加载失败'
            target.src = '/placeholder-error.png'
          }}
        />

        {/* SVG Highlight Overlays (passed as children) */}
        {children}
      </div>
    </div>
  )
}
