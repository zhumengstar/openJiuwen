/**
 * Material Category Card Component
 *
 * Compact card component for displaying material review summary by category.
 * Used in credit approval page to show 8 materials grouped into 4 categories.
 *
 * Design:
 * - Compact card layout (min-w-[240px])
 * - Category name with pass count (2/2 通过)
 * - Reviewer name
 * - Material list with status icons
 * - Review time and summary
 *
 * @see docs/页面设计/credit-approval.md - Chapter 6
 */

import type { MaterialCategorySummary } from '@/types/credit-approval'

export function MaterialCategoryCard({ category }: { category: MaterialCategorySummary }) {
  return (
    <div className="bg-gray-50 rounded-md p-4 min-w-[240px]">
      {/* Category Title */}
      <div className="text-sm font-semibold text-gray-700 mb-3">
        {category.category} ({category.passedCount}/{category.totalCount} 通过)
      </div>

      {/* Reviewer */}
      <div className="text-xs text-blue-600 font-medium mb-3">
        审核人:{category.reviewer}
      </div>

      {/* Material List */}
      <div className="space-y-2">
        {category.materials.map((material) => (
          <div key={material.materialName} className="text-sm">
            <div className="flex items-center gap-1">
              <span className="text-green-500">✅</span>
              <span className="font-medium text-gray-800">{material.materialName}</span>
            </div>
            <div className="text-xs text-gray-400 ml-5">
              {material.reviewTime.slice(5)} · {material.summary}
            </div>
          </div>
        ))}
      </div>
    </div>
  )
}
