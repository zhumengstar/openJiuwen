/**
 * LoadingSpinner Component
 *
 * Reusable loading animation component with spinner and message.
 * Used throughout the app for loading states during async operations.
 *
 * @example
 * ```tsx
 * <LoadingSpinner message="正在加载..." />
 * <LoadingSpinner message="正在处理..." size="lg" />
 * ```
 */

'use client'

interface LoadingSpinnerProps {
  /** Message to display below the spinner */
  message?: string
  /** Size variant: 'sm' | 'md' | 'lg' */
  size?: 'sm' | 'md' | 'lg'
  /** Additional CSS classes */
  className?: string
}

const sizeClasses = {
  sm: 'w-4 h-4',
  md: 'w-5 h-5',
  lg: 'w-8 h-8'
}

const textSizeClasses = {
  sm: 'text-xs',
  md: 'text-sm',
  lg: 'text-base'
}

export function LoadingSpinner({
  message = '加载中...',
  size = 'md',
  className = ''
}: LoadingSpinnerProps) {
  return (
    <div className={`flex flex-col items-center justify-center py-8 text-gray-500 ${className}`}>
      <div className="flex items-center gap-2">
        {/* Spinning circle */}
        <div className={`${sizeClasses[size]} border-2 border-blue-500 border-t-transparent rounded-full animate-spin`} />

        {/* Optional message */}
        {message && (
          <span className={`${textSizeClasses[size]} text-gray-600`}>{message}</span>
        )}
      </div>
    </div>
  )
}

/**
 * CompactLoadingSpinner - Smaller variant for inline loading states
 */
interface CompactLoadingSpinnerProps {
  message?: string
  size?: 'sm' | 'md'
  className?: string
}

export function CompactLoadingSpinner({
  message = '处理中...',
  size = 'sm',
  className = ''
}: CompactLoadingSpinnerProps) {
  return (
    <div className={`flex items-center gap-2 ${className}`}>
      <div className={`${sizeClasses[size]} border-2 border-blue-500 border-t-transparent rounded-full animate-spin`} />
      {message && <span className="text-sm text-gray-600">{message}</span>}
    </div>
  )
}

/**
 * FullPageLoading - Full page loading overlay
 */
interface FullPageLoadingProps {
  message?: string
}

export function FullPageLoading({ message = '正在加载...' }: FullPageLoadingProps) {
  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-white/80 backdrop-blur-sm">
      <div className="flex flex-col items-center gap-4">
        <div className="w-12 h-12 border-4 border-blue-500 border-t-transparent rounded-full animate-spin" />
        <p className="text-base font-medium text-gray-700">{message}</p>
      </div>
    </div>
  )
}
