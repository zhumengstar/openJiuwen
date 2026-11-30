/**
 * Shared Components Export Index
 *
 * 导出所有共享组件和工具函数
 */

// StatusBadge Component
export { StatusBadge } from "./StatusBadge"
export type { StatusBadgeProps } from "./StatusBadge"

// StatusBadge Utils
export {
  // Enums
  ApplicationStatus,
  MaterialReviewStatus,

  // Mappings
  StatusTextMap,
  MaterialStatusTextMap,
  StageStatusMapping,
  StatusTransitionRules,

  // Functions
  mapApplicationStatusToBadge,
  mapMaterialStatusToBadge,
  getStatusText,
} from "./StatusBadge.utils"
