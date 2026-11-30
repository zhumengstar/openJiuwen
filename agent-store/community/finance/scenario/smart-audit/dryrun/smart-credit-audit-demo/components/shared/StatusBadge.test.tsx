/**
 * StatusBadge Component Tests
 *
 * 测试覆盖:
 * - 组件渲染
 * - 状态样式
 * - 尺寸变体
 * - 图标显示
 * - 工具函数
 */

import { render, screen } from "@testing-library/react"
import { describe, it, expect } from "vitest"
import { StatusBadge } from "./StatusBadge"
import {
  ApplicationStatus,
  MaterialReviewStatus,
  mapApplicationStatusToBadge,
  mapMaterialStatusToBadge,
  getStatusText,
} from "./StatusBadge.utils"

describe("StatusBadge Component", () => {
  /**
   * 基础渲染测试
   */
  describe("Rendering", () => {
    it("renders badge with text content", () => {
      render(<StatusBadge status="pending">待审核</StatusBadge>)
      expect(screen.getByText("待审核")).toBeInTheDocument()
    })

    it("renders with default pending status", () => {
      const { container } = render(<StatusBadge>测试</StatusBadge>)
      const badge = container.firstChild as HTMLElement
      expect(badge).toHaveClass("bg-warning-50")
    })

    it("applies custom className", () => {
      const { container } = render(
        <StatusBadge status="success" className="custom-class">
          已通过
        </StatusBadge>
      )
      const badge = container.firstChild as HTMLElement
      expect(badge).toHaveClass("custom-class")
    })

    it("forwards HTML attributes", () => {
      const { container } = render(
        <StatusBadge status="pending" data-testid="test-badge">
          测试
        </StatusBadge>
      )
      const badge = container.firstChild as HTMLElement
      expect(badge).toHaveAttribute("data-testid", "test-badge")
    })
  })

  /**
   * 状态样式测试
   */
  describe("Status Styles", () => {
    const statusTests = [
      { status: "submitted" as const, bgClass: "bg-gray-100" },
      { status: "pending" as const, bgClass: "bg-warning-50" },
      { status: "processing" as const, bgClass: "bg-info-50" },
      { status: "success" as const, bgClass: "bg-success-50" },
      { status: "rejected" as const, bgClass: "bg-danger-50" },
      { status: "supplement" as const, bgClass: "bg-warning-50" },
      { status: "completed" as const, bgClass: "bg-success-100" },
    ]

    statusTests.forEach(({ status, bgClass }) => {
      it(`applies correct styles for ${status} status`, () => {
        const { container } = render(
          <StatusBadge status={status}>{status}</StatusBadge>
        )
        const badge = container.firstChild as HTMLElement
        expect(badge).toHaveClass(bgClass)
      })
    })

    it("applies border classes", () => {
      const { container } = render(
        <StatusBadge status="success">已通过</StatusBadge>
      )
      const badge = container.firstChild as HTMLElement
      expect(badge).toHaveClass("border-success-200")
    })

    it("applies text color classes", () => {
      const { container } = render(
        <StatusBadge status="rejected">已驳回</StatusBadge>
      )
      const badge = container.firstChild as HTMLElement
      expect(badge).toHaveClass("text-danger-700")
    })

    it("applies dark mode classes", () => {
      const { container } = render(
        <StatusBadge status="pending">待审核</StatusBadge>
      )
      const badge = container.firstChild as HTMLElement
      expect(badge).toHaveClass("dark:bg-warning-950")
      expect(badge).toHaveClass("dark:text-warning-400")
    })
  })

  /**
   * 尺寸变体测试
   */
  describe("Size Variants", () => {
    it("renders small size correctly", () => {
      const { container } = render(
        <StatusBadge status="pending" size="sm">
          小尺寸
        </StatusBadge>
      )
      const badge = container.firstChild as HTMLElement
      expect(badge).toHaveClass("px-2", "py-0.5", "text-xs")
    })

    it("renders medium size correctly (default)", () => {
      const { container } = render(
        <StatusBadge status="pending" size="md">
          标准尺寸
        </StatusBadge>
      )
      const badge = container.firstChild as HTMLElement
      expect(badge).toHaveClass("px-2.5", "py-0.5", "text-xs")
    })

    it("renders large size correctly", () => {
      const { container } = render(
        <StatusBadge status="pending" size="lg">
          大尺寸
        </StatusBadge>
      )
      const badge = container.firstChild as HTMLElement
      expect(badge).toHaveClass("px-3", "py-1", "text-sm")
    })
  })

  /**
   * 图标测试
   */
  describe("Icons", () => {
    it("does not show icon when showIcon is false (default)", () => {
      const { container } = render(
        <StatusBadge status="pending">待审核</StatusBadge>
      )
      expect(container.querySelector("svg")).not.toBeInTheDocument()
    })

    it("shows default icon when showIcon is true", () => {
      const { container } = render(
        <StatusBadge status="processing" showIcon>
          审核中
        </StatusBadge>
      )
      expect(container.querySelector("svg")).toBeInTheDocument()
    })

    it("shows custom icon when provided", () => {
      const customIcon = <svg data-testid="custom-icon" />
      const { container } = render(
        <StatusBadge status="success" icon={customIcon}>
          已通过
        </StatusBadge>
      )
      expect(container.querySelector('[data-testid="custom-icon"]')).toBeInTheDocument()
    })

    it("custom icon takes precedence over showIcon", () => {
      const customIcon = <svg data-testid="custom-icon" />
      const { container } = render(
        <StatusBadge status="success" showIcon icon={customIcon}>
          已通过
        </StatusBadge>
      )
      // 应该只有一个图标（自定义图标）
      const icons = container.querySelectorAll("svg")
      expect(icons).toHaveLength(1)
      expect(icons[0]).toHaveAttribute("data-testid", "custom-icon")
    })

    it("displays different icons for different statuses", () => {
      const { container: processingContainer } = render(
        <StatusBadge status="processing" showIcon>审核中</StatusBadge>
      )
      const { container: successContainer } = render(
        <StatusBadge status="success" showIcon>已通过</StatusBadge>
      )

      const processingIcon = processingContainer.querySelector("svg")
      const successIcon = successContainer.querySelector("svg")

      expect(processingIcon).toBeInTheDocument()
      expect(successIcon).toBeInTheDocument()

      // processing 状态应该有动画类
      expect(processingIcon).toHaveClass("animate-spin")
      // success 状态不应该有动画类
      expect(successIcon).not.toHaveClass("animate-spin")
    })
  })

  /**
   * 辅助功能测试
   */
  describe("Accessibility", () => {
    it("has focus ring styles", () => {
      const { container } = render(
        <StatusBadge status="pending">待审核</StatusBadge>
      )
      const badge = container.firstChild as HTMLElement
      expect(badge).toHaveClass(
        "focus:outline-none",
        "focus:ring-2",
        "focus:ring-ring",
        "focus:ring-offset-2"
      )
    })

    it("has transition classes", () => {
      const { container } = render(
        <StatusBadge status="pending">待审核</StatusBadge>
      )
      const badge = container.firstChild as HTMLElement
      expect(badge).toHaveClass("transition-colors")
    })
  })
})

describe("StatusBadge Utils", () => {
  /**
   * mapApplicationStatusToBadge 测试
   */
  describe("mapApplicationStatusToBadge", () => {
    it("maps submitted statuses correctly", () => {
      expect(mapApplicationStatusToBadge(ApplicationStatus.SUBMITTED)).toBe("submitted")
      expect(mapApplicationStatusToBadge(ApplicationStatus.UPLOADING)).toBe("submitted")
    })

    it("maps pending statuses correctly", () => {
      expect(mapApplicationStatusToBadge(ApplicationStatus.PENDING_REVIEW)).toBe("pending")
      expect(mapApplicationStatusToBadge(ApplicationStatus.PENDING_APPROVAL)).toBe("pending")
    })

    it("maps processing statuses correctly", () => {
      expect(mapApplicationStatusToBadge(ApplicationStatus.REVIEWING)).toBe("processing")
      expect(mapApplicationStatusToBadge(ApplicationStatus.APPROVING)).toBe("processing")
    })

    it("maps success statuses correctly", () => {
      expect(mapApplicationStatusToBadge(ApplicationStatus.REVIEW_PASSED)).toBe("success")
      expect(mapApplicationStatusToBadge(ApplicationStatus.APPROVED)).toBe("success")
    })

    it("maps rejected statuses correctly", () => {
      expect(mapApplicationStatusToBadge(ApplicationStatus.REVIEW_REJECTED)).toBe("supplement")
      expect(mapApplicationStatusToBadge(ApplicationStatus.APPROVAL_REJECTED)).toBe("rejected")
      expect(mapApplicationStatusToBadge(ApplicationStatus.CANCELLED)).toBe("rejected")
    })

    it("maps completed status correctly", () => {
      expect(mapApplicationStatusToBadge(ApplicationStatus.COMPLETED)).toBe("completed")
    })

    it("maps supplement status correctly", () => {
      expect(mapApplicationStatusToBadge(ApplicationStatus.WAITING_SUPPLEMENT)).toBe("supplement")
    })

    it("returns pending for unknown status", () => {
      // @ts-expect-error - 测试未知状态
      expect(mapApplicationStatusToBadge("unknown" as ApplicationStatus)).toBe("pending")
    })
  })

  /**
   * mapMaterialStatusToBadge 测试
   */
  describe("mapMaterialStatusToBadge", () => {
    it("maps material statuses correctly", () => {
      expect(mapMaterialStatusToBadge(MaterialReviewStatus.PENDING)).toBe("pending")
      expect(mapMaterialStatusToBadge(MaterialReviewStatus.PROCESSING)).toBe("processing")
      expect(mapMaterialStatusToBadge(MaterialReviewStatus.PASSED)).toBe("success")
      expect(mapMaterialStatusToBadge(MaterialReviewStatus.REJECTED)).toBe("rejected")
      expect(mapMaterialStatusToBadge(MaterialReviewStatus.SUPPLEMENT)).toBe("supplement")
    })

    it("returns pending for unknown material status", () => {
      // @ts-expect-error - 测试未知状态
      expect(mapMaterialStatusToBadge("unknown" as MaterialReviewStatus)).toBe("pending")
    })
  })

  /**
   * getStatusText 测试
   */
  describe("getStatusText", () => {
    it("returns correct text for application statuses", () => {
      expect(getStatusText(ApplicationStatus.SUBMITTED)).toBe("待提交")
      expect(getStatusText(ApplicationStatus.PENDING_REVIEW)).toBe("待审核")
      expect(getStatusText(ApplicationStatus.REVIEWING)).toBe("审核中")
      expect(getStatusText(ApplicationStatus.REVIEW_PASSED)).toBe("审核通过")
      expect(getStatusText(ApplicationStatus.APPROVED)).toBe("已批准")
      expect(getStatusText(ApplicationStatus.APPROVAL_REJECTED)).toBe("审批拒绝")
      expect(getStatusText(ApplicationStatus.WAITING_SUPPLEMENT)).toBe("待补件")
      expect(getStatusText(ApplicationStatus.COMPLETED)).toBe("已完成")
    })

    it("returns correct text for material statuses", () => {
      expect(getStatusText(MaterialReviewStatus.PENDING)).toBe("待审核")
      expect(getStatusText(MaterialReviewStatus.PROCESSING)).toBe("审核中")
      expect(getStatusText(MaterialReviewStatus.PASSED)).toBe("已通过")
      expect(getStatusText(MaterialReviewStatus.REJECTED)).toBe("未通过")
      expect(getStatusText(MaterialReviewStatus.SUPPLEMENT)).toBe("补件中")
    })

    it("returns status string for unknown status", () => {
      // @ts-expect-error - 测试未知状态
      expect(getStatusText("unknown")).toBe("unknown")
    })
  })

  /**
   * 状态枚举测试
   */
  describe("Status Enums", () => {
    it("ApplicationStatus has all required values", () => {
      expect(ApplicationStatus.SUBMITTED).toBe("submitted")
      expect(ApplicationStatus.PENDING_REVIEW).toBe("pending_review")
      expect(ApplicationStatus.REVIEWING).toBe("reviewing")
      expect(ApplicationStatus.REVIEW_PASSED).toBe("review_passed")
      expect(ApplicationStatus.REVIEW_REJECTED).toBe("review_rejected")
      expect(ApplicationStatus.PENDING_APPROVAL).toBe("pending_approval")
      expect(ApplicationStatus.APPROVING).toBe("approving")
      expect(ApplicationStatus.APPROVED).toBe("approved")
      expect(ApplicationStatus.APPROVAL_REJECTED).toBe("approval_rejected")
      expect(ApplicationStatus.WAITING_SUPPLEMENT).toBe("waiting_supplement")
      expect(ApplicationStatus.COMPLETED).toBe("completed")
      expect(ApplicationStatus.CANCELLED).toBe("cancelled")
    })

    it("MaterialReviewStatus has all required values", () => {
      expect(MaterialReviewStatus.PENDING).toBe("pending")
      expect(MaterialReviewStatus.PROCESSING).toBe("processing")
      expect(MaterialReviewStatus.PASSED).toBe("success")
      expect(MaterialReviewStatus.REJECTED).toBe("rejected")
      expect(MaterialReviewStatus.SUPPLEMENT).toBe("supplement")
    })
  })
})

/**
 * 集成测试示例
 */
describe("StatusBadge Integration", () => {
  it("works in a table cell", () => {
    const { container } = render(
      <table>
        <tbody>
          <tr>
            <td>
              <StatusBadge status="pending" size="sm">
                待审核
              </StatusBadge>
            </td>
          </tr>
        </tbody>
      </table>
    )
    expect(screen.getByText("待审核")).toBeInTheDocument()
  })

  it("works with status mapping utilities", () => {
    const appStatus = ApplicationStatus.PENDING_REVIEW
    const badgeStatus = mapApplicationStatusToBadge(appStatus)
    const statusText = getStatusText(appStatus)

    const { container } = render(
      <StatusBadge status={badgeStatus}>{statusText}</StatusBadge>
    )

    expect(screen.getByText("待审核")).toBeInTheDocument()
    expect(container.firstChild).toHaveClass("bg-warning-50")
  })

  it("handles status changes", () => {
    const { container, rerender } = render(
      <StatusBadge status="pending">待审核</StatusBadge>
    )

    expect(container.firstChild).toHaveClass("bg-warning-50")

    rerender(<StatusBadge status="success">已通过</StatusBadge>)

    expect(container.firstChild).toHaveClass("bg-success-50")
  })
})
