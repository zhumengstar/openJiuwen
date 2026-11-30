/**
 * Material Summary Component
 *
 * Container component that displays the material review summary
 * with compact category cards in a responsive grid layout.
 *
 * Layout:
 * - 4 columns on large screens (lg:grid-cols-4)
 * - 2 columns on medium screens (md:grid-cols-2)
 * - 1 column on small screens (grid-cols-1)
 *
 * @see docs/页面设计/credit-approval.md - Chapter 6
 */

import { MaterialCategoryCard } from './material-category-card'
import { MaterialReviewSummary as MaterialReviewSummaryType } from '@/types/credit-approval'

interface MaterialSummaryProps {
  data: MaterialReviewSummaryType
}

export function MaterialSummary({ data }: MaterialSummaryProps) {
  return (
    <div
      className="bg-white border border-gray-200 rounded-lg p-6"
      data-testid="material-summary"
    >
      {/* Title and Review Info */}
      <h2 className="text-lg font-semibold text-gray-900 mb-2">📋 材料审核汇总</h2>

      <div className="text-sm text-gray-600 mb-4">
        <span>审核人员:{data.reviewer}</span>
        <span className="mx-2">|</span>
        <span>审核完成时间:{data.reviewCompletedTime}</span>
        <span className="mx-2">|</span>
        <span className="text-green-600 font-medium">
          全部通过 {data.passedMaterials}/{data.totalMaterials}
        </span>
      </div>

      {/* Material Category Cards Grid */}
      <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-4 gap-4">
        {data.categories.map((category) => (
          <MaterialCategoryCard key={category.category} category={category} />
        ))}
      </div>
    </div>
  )
}
