/**
 * StatusBadge Utilities - 状态徽章工具函数
 *
 * 提供状态映射、类型转换等辅助功能
 */

/**
 * 应用状态枚举 - 与业务逻辑对应
 */
export enum ApplicationStatus {
  // 材料上传录入阶段
  SUBMITTED = "submitted",           // 待提交
  UPLOADING = "uploading",           // 上传中
  WAITING_SUPPLEMENT = "waiting_supplement", // 待补件

  // 材料录入审核阶段
  PENDING_REVIEW = "pending_review", // 待审核
  REVIEWING = "reviewing",           // 审核中
  REVIEW_REJECTED = "review_rejected", // 审核打回
  REVIEW_PASSED = "review_passed",   // 审核通过

  // 信贷业务审批阶段
  PENDING_APPROVAL = "pending_approval", // 待审批
  APPROVING = "approving",           // 审批中
  APPROVED = "approved",             // 已批准
  APPROVAL_REJECTED = "approval_rejected", // 审批拒绝

  // 通用状态
  COMPLETED = "completed",           // 已完成
  CANCELLED = "cancelled",           // 已取消
}

/**
 * 材料审核状态枚举
 */
export enum MaterialReviewStatus {
  PENDING = "pending",               // 待审核
  PROCESSING = "processing",         // 审核中
  PASSED = "success",                // 已通过
  REJECTED = "rejected",             // 未通过
  SUPPLEMENT = "supplement",         // 补件中
}

/**
 * 状态显示文本映射
 */
export const StatusTextMap: Record<ApplicationStatus, string> = {
  [ApplicationStatus.SUBMITTED]: "待提交",
  [ApplicationStatus.UPLOADING]: "上传中",
  [ApplicationStatus.WAITING_SUPPLEMENT]: "待补件",

  [ApplicationStatus.PENDING_REVIEW]: "待审核",
  [ApplicationStatus.REVIEWING]: "审核中",
  [ApplicationStatus.REVIEW_REJECTED]: "审核打回",
  [ApplicationStatus.REVIEW_PASSED]: "审核通过",

  [ApplicationStatus.PENDING_APPROVAL]: "待审批",
  [ApplicationStatus.APPROVING]: "审批中",
  [ApplicationStatus.APPROVED]: "已批准",
  [ApplicationStatus.APPROVAL_REJECTED]: "审批拒绝",

  [ApplicationStatus.COMPLETED]: "已完成",
  [ApplicationStatus.CANCELLED]: "已取消",
}

/**
 * 材料审核状态显示文本映射
 */
export const MaterialStatusTextMap: Record<MaterialReviewStatus, string> = {
  [MaterialReviewStatus.PENDING]: "待审核",
  [MaterialReviewStatus.PROCESSING]: "审核中",
  [MaterialReviewStatus.PASSED]: "已通过",
  [MaterialReviewStatus.REJECTED]: "未通过",
  [MaterialReviewStatus.SUPPLEMENT]: "补件中",
}

/**
 * 业务状态 → Badge 状态类型映射
 */
export function mapApplicationStatusToBadge(
  status: ApplicationStatus
): "submitted" | "pending" | "processing" | "success" | "rejected" | "supplement" | "completed" {
  switch (status) {
    case ApplicationStatus.SUBMITTED:
    case ApplicationStatus.UPLOADING:
      return "submitted"

    case ApplicationStatus.WAITING_SUPPLEMENT:
    case ApplicationStatus.REVIEW_REJECTED:
      return "supplement"

    case ApplicationStatus.PENDING_REVIEW:
    case ApplicationStatus.PENDING_APPROVAL:
      return "pending"

    case ApplicationStatus.REVIEWING:
    case ApplicationStatus.APPROVING:
      return "processing"

    case ApplicationStatus.REVIEW_PASSED:
    case ApplicationStatus.APPROVED:
      return "success"

    case ApplicationStatus.APPROVAL_REJECTED:
    case ApplicationStatus.CANCELLED:
      return "rejected"

    case ApplicationStatus.COMPLETED:
      return "completed"

    default:
      return "pending"
  }
}

/**
 * 材料审核状态 → Badge 状态类型映射
 */
export function mapMaterialStatusToBadge(
  status: MaterialReviewStatus
): "submitted" | "pending" | "processing" | "success" | "rejected" | "supplement" | "completed" {
  switch (status) {
    case MaterialReviewStatus.PENDING:
      return "pending"
    case MaterialReviewStatus.PROCESSING:
      return "processing"
    case MaterialReviewStatus.PASSED:
      return "success"
    case MaterialReviewStatus.REJECTED:
      return "rejected"
    case MaterialReviewStatus.SUPPLEMENT:
      return "supplement"
    default:
      return "pending"
  }
}

/**
 * 获取状态显示文本
 */
export function getStatusText(
  status: ApplicationStatus | MaterialReviewStatus
): string {
  // 注意：传入的是枚举值（如 "submitted"），需要按值查找，
  // `in` 运算符检查的是枚举 key，对 value 输入永远失配。
  const appValues = Object.values(ApplicationStatus) as string[]
  if (appValues.includes(status as string)) {
    return StatusTextMap[status as ApplicationStatus]
  }
  const materialValues = Object.values(MaterialReviewStatus) as string[]
  if (materialValues.includes(status as string)) {
    return MaterialStatusTextMap[status as MaterialReviewStatus]
  }
  return status
}

/**
 * 阶段与状态对应关系（来自 V3 需求文档）
 */
export const StageStatusMapping = {
  "材料上传录入": [
    ApplicationStatus.SUBMITTED,
    ApplicationStatus.UPLOADING,
    ApplicationStatus.WAITING_SUPPLEMENT,
  ],
  "材料录入审核": [
    ApplicationStatus.PENDING_REVIEW,
    ApplicationStatus.REVIEWING,
    ApplicationStatus.REVIEW_PASSED,
  ],
  "信贷业务审批": [
    ApplicationStatus.PENDING_APPROVAL,
    ApplicationStatus.APPROVING,
    ApplicationStatus.APPROVED,
    ApplicationStatus.APPROVAL_REJECTED,
  ],
}

/**
 * 状态流转规则（V3 需求文档）
 */
export const StatusTransitionRules = {
  // 材料审核打回 → 回到材料上传录入，状态变为待补件
  [ApplicationStatus.REVIEW_REJECTED]: ApplicationStatus.WAITING_SUPPLEMENT,

  // 材料审核通过 → 进入信贷业务审批，状态变为待审批
  [ApplicationStatus.REVIEW_PASSED]: ApplicationStatus.PENDING_APPROVAL,

  // 进入审核页面 → 待审核自动变为审核中
  [ApplicationStatus.PENDING_REVIEW]: ApplicationStatus.REVIEWING,

  // 进入审批页面 → 待审批自动变为审批中
  [ApplicationStatus.PENDING_APPROVAL]: ApplicationStatus.APPROVING,
}
