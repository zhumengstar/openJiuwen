import * as React from "react"
import { cva, type VariantProps } from "class-variance-authority"
import { cn } from "@/lib/utils"

/**
 * StatusBadge Component - 状态徽章组件
 *
 * 设计规范: 遵循 design-system/MASTER.md 规范
 * 用途: 显示信贷审核流程中的各种状态
 *
 * @example
 * <StatusBadge status="pending">待审核</StatusBadge>
 * <StatusBadge status="success">已通过</StatusBadge>
 * <StatusBadge status="warning">待补件</StatusBadge>
 */

const statusBadgeVariants = cva(
  // 基础样式: inline-flex + 圆角 + 内边距 + 字体样式
  "inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-xs font-semibold transition-colors focus:outline-none focus:ring-2 focus:ring-ring focus:ring-offset-2",
  {
    variants: {
      // 状态变体 - 遵循 MASTER.md 的状态色彩映射
      status: {
        // 待提交 - 初始状态 (灰色)
        "submitted":
          "bg-gray-100 text-gray-700 border-gray-300 " +
          "dark:bg-gray-dark-100 dark:text-gray-dark-700 dark:border-gray-dark-300",

        // 待审核 - 进行中 (橙色警告)
        "pending":
          "bg-warning-50 text-warning-700 border-warning-200 " +
          "dark:bg-warning-950 dark:text-warning-400 dark:border-warning-800",

        // 审核中 - 处理中 (蓝色信息)
        "processing":
          "bg-info-50 text-info-700 border-info-200 " +
          "dark:bg-info-950 dark:text-info-400 dark:border-info-800",

        // 已通过 - 成功 (绿色)
        "success":
          "bg-success-50 text-success-700 border-success-200 " +
          "dark:bg-success-950 dark:text-success-400 dark:border-success-800",

        // 已驳回 - 失败 (红色)
        "rejected":
          "bg-danger-50 text-danger-700 border-danger-200 " +
          "dark:bg-danger-950 dark:text-danger-400 dark:border-danger-800",

        // 补件中 - 需要操作 (橙色)
        "supplement":
          "bg-warning-50 text-warning-700 border-warning-200 " +
          "dark:bg-warning-950 dark:text-warning-400 dark:border-warning-800",

        // 已完成 - 流程结束 (深绿色)
        "completed":
          "bg-success-100 text-success-800 border-success-300 " +
          "dark:bg-success-900 dark:text-success-300 dark:border-success-700",
      },

      // 尺寸变体
      size: {
        sm: "px-2 py-0.5 text-xs",    // 小尺寸: 12px
        md: "px-2.5 py-0.5 text-xs",  // 标准尺寸: 12px (默认)
        lg: "px-3 py-1 text-sm",      // 大尺寸: 14px
      },
    },

    // 默认值
    defaultVariants: {
      status: "pending",
      size: "md",
    },
  }
)

export interface StatusBadgeProps
  extends React.HTMLAttributes<HTMLDivElement>,
    VariantProps<typeof statusBadgeVariants> {
  /**
   * 状态类型
   * - submitted: 待提交 (灰色)
   * - pending: 待审核 (橙色)
   * - processing: 审核中 (蓝色)
   * - success: 已通过 (绿色)
   * - rejected: 已驳回 (红色)
   * - supplement: 补件中 (橙色)
   * - completed: 已完成 (深绿色)
   */
  status?: "submitted" | "pending" | "processing" | "success" | "rejected" | "supplement" | "completed"

  /**
   * 尺寸
   * - sm: 小尺寸
   * - md: 标准尺寸
   * - lg: 大尺寸
   */
  size?: "sm" | "md" | "lg"

  /**
   * 是否显示图标
   */
  showIcon?: boolean

  /**
   * 自定义图标（React 元素）
   */
  icon?: React.ReactNode
}

/**
 * 状态图标组件
 */
const StatusIcons = {
  submitted: null, // 待提交无图标
  pending: (
    <svg className="w-3 h-3" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
      <path strokeLinecap="round" strokeLinejoin="round" d="M12 8v4l3 3m6-3a9 9 0 11-18 0 9 9 0 0118 0z" />
    </svg>
  ),
  processing: (
    <svg className="w-3 h-3 animate-spin" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
      <path strokeLinecap="round" strokeLinejoin="round" d="M4 4v5h.582m15.356 2A8.001 8.001 0 004.582 9m0 0H9m11 11v-5h-.581m0 0a8.003 8.003 0 01-15.357-2m15.357 2H15" />
    </svg>
  ),
  success: (
    <svg className="w-3 h-3" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
      <path strokeLinecap="round" strokeLinejoin="round" d="M5 13l4 4L19 7" />
    </svg>
  ),
  rejected: (
    <svg className="w-3 h-3" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
      <path strokeLinecap="round" strokeLinejoin="round" d="M6 18L18 6M6 6l12 12" />
    </svg>
  ),
  supplement: (
    <svg className="w-3 h-3" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
      <path strokeLinecap="round" strokeLinejoin="round" d="M12 9v2m0 4h.01m-6.938 4h13.856c1.54 0 2.502-1.667 1.732-3L13.732 4c-.77-1.333-2.694-1.333-3.464 0L3.34 16c-.77 1.333.192 3 1.732 3z" />
    </svg>
  ),
  completed: (
    <svg className="w-3 h-3" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
      <path strokeLinecap="round" strokeLinejoin="round" d="M9 12l2 2 4-4m6 2a9 9 0 11-18 0 9 9 0 0118 0z" />
    </svg>
  ),
}

function StatusBadge({
  className,
  status = "pending",
  size = "md",
  showIcon = false,
  icon,
  children,
  ...props
}: StatusBadgeProps) {
  // 如果提供了自定义图标，使用自定义图标；否则根据状态选择默认图标
  const iconToShow = icon || (showIcon ? StatusIcons[status] : null)

  return (
    <div
      className={cn(statusBadgeVariants({ status, size }), className)}
      {...props}
    >
      {iconToShow}
      {children}
    </div>
  )
}

export { StatusBadge, statusBadgeVariants }
