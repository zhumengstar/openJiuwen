/**
 * Material Review Component Types
 */

export interface MaterialFile {
  id: string
  url: string
  pageNumber: number
  fileName: string
}

export interface Coordinates {
  x: number
  y: number
  width: number
  height: number
}

export interface Highlight {
  pageNumber: number
  coordinates: Coordinates
}

export interface DocumentPreviewProps {
  files: MaterialFile[]
  currentPage: number
  isLoading?: boolean
  highlight?: Highlight
  errorPages?: Set<number>
  onPageChange?: (page: number) => void
  onHighlightClear?: () => void
}

export type ZoomLevel = 50 | 75 | 100 | 125 | 150 | 200

export type RotationAngle = 0 | 90 | 180 | 270
