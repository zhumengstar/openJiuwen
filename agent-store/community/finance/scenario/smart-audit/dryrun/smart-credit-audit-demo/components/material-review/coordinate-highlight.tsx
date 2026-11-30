/**
 * Coordinate Highlight Overlay Component
 *
 * SVG overlay for highlighting specific regions on document images
 */

import { Coordinates } from './types'

interface CoordinateHighlightProps {
  coordinates: Coordinates
  onClick?: () => void
}

export function CoordinateHighlight({
  coordinates,
  onClick,
}: CoordinateHighlightProps) {
  return (
    <div
      data-testid="highlight-overlay"
      className="absolute border-2 border-blue-500 bg-blue-500/10 pointer-events-auto cursor-pointer"
      style={{
        left: `${coordinates.x}px`,
        top: `${coordinates.y}px`,
        width: `${coordinates.width}px`,
        height: `${coordinates.height}px`,
      }}
      onClick={onClick}
    />
  )
}
