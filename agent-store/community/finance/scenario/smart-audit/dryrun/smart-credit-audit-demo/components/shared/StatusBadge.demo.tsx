/**
 * StatusBadge Component - 使用示例和演示
 *
 * 此文件展示了 StatusBadge 组件的各种使用场景
 */

import { StatusBadge } from "./StatusBadge"
import {
  ApplicationStatus,
  MaterialReviewStatus,
  mapApplicationStatusToBadge,
  mapMaterialStatusToBadge,
  getStatusText,
} from "./StatusBadge.utils"

/**
 * ============================================================================
 * 示例 1: 基础用法 - 直接使用组件
 * ============================================================================
 */
export function BasicUsageExamples() {
  return (
    <div className="space-y-4 p-6">
      <h3 className="text-lg font-semibold">基础用法</h3>

      {/* 各种状态示例 */}
      <div className="flex flex-wrap gap-3">
        <StatusBadge status="submitted">待提交</StatusBadge>
        <StatusBadge status="pending">待审核</StatusBadge>
        <StatusBadge status="processing">审核中</StatusBadge>
        <StatusBadge status="success">已通过</StatusBadge>
        <StatusBadge status="rejected">已驳回</StatusBadge>
        <StatusBadge status="supplement">补件中</StatusBadge>
        <StatusBadge status="completed">已完成</StatusBadge>
      </div>
    </div>
  )
}

/**
 * ============================================================================
 * 示例 2: 带图标的状态徽章
 * ============================================================================
 */
export function WithIconExamples() {
  return (
    <div className="space-y-4 p-6">
      <h3 className="text-lg font-semibold">带图标的状态徽章</h3>

      {/* 显示默认图标 */}
      <div className="flex flex-wrap gap-3">
        <StatusBadge status="pending" showIcon>
          待审核
        </StatusBadge>
        <StatusBadge status="processing" showIcon>
          审核中
        </StatusBadge>
        <StatusBadge status="success" showIcon>
          已通过
        </StatusBadge>
        <StatusBadge status="rejected" showIcon>
          已驳回
        </StatusBadge>
        <StatusBadge status="supplement" showIcon>
          补件中
        </StatusBadge>
      </div>
    </div>
  )
}

/**
 * ============================================================================
 * 示例 3: 不同尺寸
 * ============================================================================
 */
export function SizeVariations() {
  return (
    <div className="space-y-4 p-6">
      <h3 className="text-lg font-semibold">尺寸变体</h3>

      <div className="flex flex-wrap items-center gap-3">
        <StatusBadge status="pending" size="sm">
          小尺寸
        </StatusBadge>
        <StatusBadge status="pending" size="md">
          标准尺寸
        </StatusBadge>
        <StatusBadge status="pending" size="lg">
          大尺寸
        </StatusBadge>
      </div>
    </div>
  )
}

/**
 * ============================================================================
 * 示例 4: 业务状态映射（应用级别）
 * ============================================================================
 */
export function ApplicationStatusMapping() {
  // 模拟申请列表数据
  const applications = [
    { id: "CR0000000002", name: "客户甲", status: ApplicationStatus.PENDING_REVIEW },
    { id: "CR0000000003", name: "客户戊", status: ApplicationStatus.REVIEWING },
    { id: "CR0000000013", name: "客户辛", status: ApplicationStatus.WAITING_SUPPLEMENT },
    { id: "CR0000000015", name: "客户丁", status: ApplicationStatus.APPROVED },
    { id: "CR0000000019", name: "客户亥", status: ApplicationStatus.REVIEW_REJECTED },
  ]

  return (
    <div className="space-y-4 p-6">
      <h3 className="text-lg font-semibold">申请列表 - 状态映射</h3>

      <table className="w-full">
        <thead>
          <tr className="border-b">
            <th className="text-left p-2">申请编号</th>
            <th className="text-left p-2">申请人</th>
            <th className="text-left p-2">状态</th>
          </tr>
        </thead>
        <tbody>
          {applications.map((app) => (
            <tr key={app.id} className="border-b">
              <td className="p-2">{app.id}</td>
              <td className="p-2">{app.name}</td>
              <td className="p-2">
                <StatusBadge status={mapApplicationStatusToBadge(app.status)}>
                  {getStatusText(app.status)}
                </StatusBadge>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

/**
 * ============================================================================
 * 示例 5: 材料审核状态映射
 * ============================================================================
 */
export function MaterialStatusMapping() {
  // 模拟材料审核数据（来自 V3 需求文档 5.2 节）
  const materials = [
    { name: "身份证", status: MaterialReviewStatus.PASSED },
    { name: "人脸核验", status: MaterialReviewStatus.PASSED },
    { name: "银行流水", status: MaterialReviewStatus.PENDING },
    { name: "社保公积金", status: MaterialReviewStatus.PASSED },
    { name: "个税申报", status: MaterialReviewStatus.PASSED },
    { name: "征信报告", status: MaterialReviewStatus.PASSED },
  ]

  return (
    <div className="space-y-4 p-6">
      <h3 className="text-lg font-semibold">材料审核 - 状态映射</h3>

      <div className="space-y-2">
        {materials.map((material, index) => (
          <div
            key={index}
            className="flex items-center justify-between p-3 border rounded-lg"
          >
            <span className="font-medium">{material.name}</span>
            <StatusBadge
              status={mapMaterialStatusToBadge(material.status)}
              showIcon
            >
              {getStatusText(material.status)}
            </StatusBadge>
          </div>
        ))}
      </div>
    </div>
  )
}

/**
 * ============================================================================
 * 示例 6: 完整演示流程（V3 需求文档 9.1 节）
 * ============================================================================
 */
export function DemoFlowTimeline() {
  // 演示流程时间线（来自 V3 需求文档 9.3 节）
  const timeline = [
    {
      time: "09:15:00",
      role: "客户经理",
      person: "MJU",
      action: "申请创建",
      status: ApplicationStatus.SUBMITTED,
    },
    {
      time: "09:30:05",
      role: "客户经理",
      person: "MJU",
      action: "材料上传完成",
      status: ApplicationStatus.PENDING_REVIEW,
    },
    {
      time: "10:15:43",
      role: "录审专员",
      person: "RFV",
      action: "审核打回",
      status: ApplicationStatus.REVIEW_REJECTED,
    },
    {
      time: "10:28:15",
      role: "客户经理",
      person: "MJU",
      action: "补件提交",
      status: ApplicationStatus.WAITING_SUPPLEMENT,
    },
    {
      time: "10:35:22",
      role: "录审专员",
      person: "RFV",
      action: "二次审核通过",
      status: ApplicationStatus.REVIEW_PASSED,
    },
  ]

  return (
    <div className="space-y-4 p-6">
      <h3 className="text-lg font-semibold">演示流程时间线</h3>

      <div className="space-y-3">
        {timeline.map((event, index) => (
          <div key={index} className="flex items-start gap-3">
            <div className="w-20 text-sm text-muted-foreground shrink-0">
              {event.time}
            </div>
            <div className="flex-1">
              <div className="flex items-center gap-2">
                <span className="font-medium">{event.role} - {event.person}</span>
                <StatusBadge
                  status={mapApplicationStatusToBadge(event.status)}
                  size="sm"
                >
                  {getStatusText(event.status)}
                </StatusBadge>
              </div>
              <div className="text-sm text-muted-foreground mt-1">
                {event.action}
              </div>
            </div>
          </div>
        ))}
      </div>
    </div>
  )
}

/**
 * ============================================================================
 * 示例 7: 深色模式支持
 * ============================================================================
 */
export function DarkModeExample() {
  return (
    <div className="space-y-4 p-6 dark">
      <h3 className="text-lg font-semibold">深色模式</h3>

      <div className="flex flex-wrap gap-3">
        <StatusBadge status="pending">待审核</StatusBadge>
        <StatusBadge status="processing">审核中</StatusBadge>
        <StatusBadge status="success">已通过</StatusBadge>
        <StatusBadge status="rejected">已驳回</StatusBadge>
        <StatusBadge status="supplement">补件中</StatusBadge>
      </div>
    </div>
  )
}

/**
 * ============================================================================
 * 示例 8: 自定义图标
 * ============================================================================
 */
export function CustomIconExample() {
  return (
    <div className="space-y-4 p-6">
      <h3 className="text-lg font-semibold">自定义图标</h3>

      <div className="flex flex-wrap gap-3">
        <StatusBadge
          status="success"
          icon={
            <svg className="w-3 h-3" fill="currentColor" viewBox="0 0 20 20">
              <path fillRule="evenodd" d="M10 18a8 8 0 100-16 8 8 0 000 16zm3.707-9.293a1 1 0 00-1.414-1.414L9 10.586 7.707 9.293a1 1 0 00-1.414 1.414l2 2a1 1 0 001.414 0l4-4z" clipRule="evenodd" />
            </svg>
          }
        >
          审核通过
        </StatusBadge>

        <StatusBadge
          status="rejected"
          icon={
            <svg className="w-3 h-3" fill="currentColor" viewBox="0 0 20 20">
              <path fillRule="evenodd" d="M10 18a8 8 0 100-16 8 8 0 000 16zM8.707 7.293a1 1 0 00-1.414 1.414L8.586 10l-1.293 1.293a1 1 0 101.414 1.414L10 11.414l1.293 1.293a1 1 0 001.414-1.414L11.414 10l1.293-1.293a1 1 0 00-1.414-1.414L10 8.586 8.707 7.293z" clipRule="evenodd" />
            </svg>
          }
        >
          审核驳回
        </StatusBadge>
      </div>
    </div>
  )
}

/**
 * ============================================================================
 * 主演示组件
 * ============================================================================
 */
export default function StatusBadgeDemo() {
  return (
    <div className="space-y-8 max-w-4xl mx-auto">
      <div className="border-b pb-4">
        <h2 className="text-2xl font-bold">StatusBadge 组件演示</h2>
        <p className="text-muted-foreground mt-2">
          遵循 design-system/MASTER.md 规范的状态徽章组件
        </p>
      </div>

      <BasicUsageExamples />
      <WithIconExamples />
      <SizeVariations />
      <ApplicationStatusMapping />
      <MaterialStatusMapping />
      <DemoFlowTimeline />
      <DarkModeExample />
      <CustomIconExample />
    </div>
  )
}
