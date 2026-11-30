/**
 * Page Selector Component
 *
 * Navigation component for multi-page OCR results
 */

'use client'

import React from 'react'

interface PageSelectorProps {
  currentPage: number
  totalPages: number
  onChange?: (page: number) => void
}

export function PageSelector({
  currentPage,
  totalPages,
  onChange
}: PageSelectorProps) {
  const pages = Array.from({ length: totalPages }, (_, i) => i + 1)

  return (
    <div className="flex items-center gap-2" role="navigation" aria-label="页面导航">
      <span className="text-sm text-gray-600">页码：</span>
      <div className="flex gap-1">
        {pages.map((page) => (
          <button
            key={page}
            type="button"
            onClick={() => onChange?.(page)}
            aria-current={currentPage === page ? 'page' : undefined}
            aria-label={`第${page}页`}
            className={`px-3 py-1 text-sm rounded transition-colors ${
              currentPage === page
                ? 'bg-blue-600 text-white'
                : 'bg-gray-100 text-gray-700 hover:bg-gray-200'
            }`}
          >
            第{page}页
          </button>
        ))}
      </div>
    </div>
  )
}
