# StatusBadge 组件文档

## 概述

`StatusBadge` 是一个遵循 `design-system/MASTER.md` 规范的状态徽章组件，用于显示智能信贷审核系统中的各种状态。

## 设计规范

### 遵循的设计原则

- **专业性优先**: 使用克制的色彩和清晰的层次
- **状态可视化**: 通过颜色快速识别审核状态
- **信息密度平衡**: 简洁但不失信息完整性
- **无障碍性**: 遵循 WCAG 2.1 AA 标准，确保色彩对比度 ≥4.5:1

### 状态色彩映射

| 状态类型 | 背景色 | 文字色 | 边框色 | 语义说明 |
|---------|-------|--------|--------|---------|
| **待提交** (`submitted`) | `bg-gray-100` | `text-gray-700` | `border-gray-300` | 初始状态，灰色中性 |
| **待审核** (`pending`) | `bg-warning-50` | `text-warning-700` | `border-warning-200` | 等待处理，橙色提示 |
| **审核中** (`processing`) | `bg-info-50` | `text-info-700` | `border-info-200` | 正在处理，蓝色进行 |
| **已通过** (`success`) | `bg-success-50` | `text-success-700` | `border-success-200` | 成功完成，绿色确认 |
| **已驳回** (`rejected`) | `bg-danger-50` | `text-danger-700` | `border-danger-200` | 审核失败，红色警示 |
| **补件中** (`supplement`) | `bg-warning-50` | `text-warning-700` | `border-warning-200` | 需要补充，橙色警告 |
| **已完成** (`completed`) | `bg-success-100` | `text-success-800` | `border-success-300` | 流程结束，深绿色 |

### 深色模式适配

所有状态均支持深色模式，自动调整色彩以确保可读性：

```tsx
// Light Mode
"bg-warning-50 text-warning-700 border-warning-200"

// Dark Mode
"dark:bg-warning-950 dark:text-warning-400 dark:border-warning-800"
```

## API 文档

### StatusBadge Props

| 属性 | 类型 | 默认值 | 说明 |
|-----|------|--------|------|
| `status` | `"submitted" \| "pending" \| "processing" \| "success" \| "rejected" \| "supplement" \| "completed"` | `"pending"` | 状态类型 |
| `size` | `"sm" \| "md" \| "lg"` | `"md"` | 尺寸变体 |
| `showIcon` | `boolean` | `false` | 是否显示默认图标 |
| `icon` | `React.ReactNode` | `undefined` | 自定义图标（优先级高于 `showIcon`） |
| `className` | `string` | `undefined` | 自定义类名 |
| `children` | `React.ReactNode` | `undefined` | 徽章内容（通常为文本） |

### 尺寸规范

| 尺寸 | 内边距 | 字体大小 | 高度 | 使用场景 |
|-----|--------|---------|------|---------|
| `sm` | `px-2 py-0.5` | `text-xs` (12px) | ~24px | 紧凑列表、表格 |
| `md` | `px-2.5 py-0.5` | `text-xs` (12px) | ~26px | 标准场景（默认） |
| `lg` | `px-3 py-1` | `text-sm` (14px) | ~32px | 重要提示、卡片 |

## 使用示例

### 基础用法

```tsx
import { StatusBadge } from "@/components/shared/StatusBadge"

// 各种状态
<StatusBadge status="submitted">待提交</StatusBadge>
<StatusBadge status="pending">待审核</StatusBadge>
<StatusBadge status="processing">审核中</StatusBadge>
<StatusBadge status="success">已通过</StatusBadge>
<StatusBadge status="rejected">已驳回</StatusBadge>
<StatusBadge status="supplement">补件中</StatusBadge>
<StatusBadge status="completed">已完成</StatusBadge>
```

### 带图标

```tsx
// 使用默认图标
<StatusBadge status="pending" showIcon>
  待审核
</StatusBadge>

// 使用自定义图标
<StatusBadge
  status="success"
  icon={<CheckIcon className="w-3 h-3" />}
>
  审核通过
</StatusBadge>
```

### 不同尺寸

```tsx
<StatusBadge status="pending" size="sm">小尺寸</StatusBadge>
<StatusBadge status="pending" size="md">标准尺寸</StatusBadge>
<StatusBadge status="pending" size="lg">大尺寸</StatusBadge>
```

### 业务状态映射（推荐）

```tsx
import {
  ApplicationStatus,
  mapApplicationStatusToBadge,
  getStatusText,
} from "@/components/shared/StatusBadge.utils"

function ApplicationList() {
  const applications = [
    { id: "CR0000000002", status: ApplicationStatus.PENDING_REVIEW },
    { id: "CR0000000003", status: ApplicationStatus.REVIEWING },
    { id: "CR0000000004", status: ApplicationStatus.APPROVED },
  ]

  return (
    <table>
      {applications.map((app) => (
        <tr key={app.id}>
          <td>{app.id}</td>
          <td>
            <StatusBadge status={mapApplicationStatusToBadge(app.status)}>
              {getStatusText(app.status)}
            </StatusBadge>
          </td>
        </tr>
      ))}
    </table>
  )
}
```

### 材料审核状态

```tsx
import {
  MaterialReviewStatus,
  mapMaterialStatusToBadge,
} from "@/components/shared/StatusBadge.utils"

function MaterialReviewList() {
  const materials = [
    { name: "身份证", status: MaterialReviewStatus.PASSED },
    { name: "银行流水", status: MaterialReviewStatus.PENDING },
  ]

  return (
    <div>
      {materials.map((material) => (
        <div key={material.name}>
          {material.name}
          <StatusBadge
            status={mapMaterialStatusToBadge(material.status)}
            showIcon
          >
            {getStatusText(material.status)}
          </StatusBadge>
        </div>
      ))}
    </div>
  )
}
```

## 工具函数

### `mapApplicationStatusToBadge(status: ApplicationStatus): BadgeStatus`

将业务状态映射到 Badge 状态类型。

```typescript
import { ApplicationStatus, mapApplicationStatusToBadge } from "@/components/shared/StatusBadge.utils"

mapApplicationStatusToBadge(ApplicationStatus.PENDING_REVIEW)
// 返回: "pending"

mapApplicationStatusToBadge(ApplicationStatus.APPROVED)
// 返回: "success"
```

### `mapMaterialStatusToBadge(status: MaterialReviewStatus): BadgeStatus`

将材料审核状态映射到 Badge 状态类型。

```typescript
import { MaterialReviewStatus, mapMaterialStatusToBadge } from "@/components/shared/StatusBadge.utils"

mapMaterialStatusToBadge(MaterialReviewStatus.PENDING)
// 返回: "pending"

mapMaterialStatusToBadge(MaterialReviewStatus.PASSED)
// 返回: "success"
```

### `getStatusText(status: ApplicationStatus | MaterialReviewStatus): string`

获取状态的显示文本。

```typescript
import { ApplicationStatus, getStatusText } from "@/components/shared/StatusBadge.utils"

getStatusText(ApplicationStatus.PENDING_REVIEW)
// 返回: "待审核"

getStatusText(ApplicationStatus.APPROVED)
// 返回: "已批准"
```

## 业务场景示例

### 场景 1: 申请列表表格

```tsx
function ApplicationTable() {
  return (
    <Table>
      <TableHeader>
        <TableRow>
          <TableHead>申请编号</TableHead>
          <TableHead>申请人</TableHead>
          <TableHead>当前阶段</TableHead>
          <TableHead>状态</TableHead>
        </TableRow>
      </TableHeader>
      <TableBody>
        {applications.map((app) => (
          <TableRow key={app.id}>
            <TableCell>{app.id}</TableCell>
            <TableCell>{app.applicant}</TableCell>
            <TableCell>{app.stage}</TableCell>
            <TableCell>
              <StatusBadge
                status={mapApplicationStatusToBadge(app.status)}
                size="sm"
              >
                {getStatusText(app.status)}
              </StatusBadge>
            </TableCell>
          </TableRow>
        ))}
      </TableBody>
    </Table>
  )
}
```

### 场景 2: 材料审核进度

```tsx
function MaterialProgress() {
  const materials = [
    { name: "身份证", status: MaterialReviewStatus.PASSED },
    { name: "人脸核验", status: MaterialReviewStatus.PASSED },
    { name: "银行流水", status: MaterialReviewStatus.REJECTED },
    { name: "社保公积金", status: MaterialReviewStatus.PASSED },
    { name: "个税申报", status: MaterialReviewStatus.PASSED },
    { name: "征信报告", status: MaterialReviewStatus.PASSED },
  ]

  const passedCount = materials.filter(m => m.status === MaterialReviewStatus.PASSED).length

  return (
    <div>
      <div className="flex items-center justify-between mb-4">
        <h3>材料审核进度</h3>
        <div className="text-sm text-muted-foreground">
          {passedCount}/{materials.length} 已完成
        </div>
      </div>

      <div className="space-y-2">
        {materials.map((material) => (
          <div
            key={material.name}
            className="flex items-center justify-between p-3 border rounded-lg"
          >
            <span className="font-medium">{material.name}</span>
            <StatusBadge
              status={mapMaterialStatusToBadge(material.status)}
              showIcon
              size="sm"
            >
              {getStatusText(material.status)}
            </StatusBadge>
          </div>
        ))}
      </div>
    </div>
  )
}
```

### 场景 3: 操作记录时间线

```tsx
function OperationTimeline() {
  const operations = [
    {
      time: "2026-01-26 10:35:22",
      role: "录审专员",
      person: "RFV",
      action: "银行流水 二次审核通过",
      status: ApplicationStatus.REVIEW_PASSED,
    },
    {
      time: "2026-01-26 10:28:15",
      role: "客户经理",
      person: "MJU",
      action: "银行流水 补件提交",
      status: ApplicationStatus.WAITING_SUPPLEMENT,
    },
    {
      time: "2026-01-26 10:15:43",
      role: "录审专员",
      person: "RFV",
      action: "银行流水 审核打回",
      status: ApplicationStatus.REVIEW_REJECTED,
    },
  ]

  return (
    <div className="space-y-4">
      {operations.map((op, index) => (
        <div key={index} className="flex items-start gap-3">
          <div className="w-32 text-sm text-muted-foreground shrink-0">
            {op.time}
          </div>
          <div className="flex-1">
            <div className="flex items-center gap-2">
              <span className="font-medium">
                {op.role} - {op.person}
              </span>
              <StatusBadge
                status={mapApplicationStatusToBadge(op.status)}
                size="sm"
              >
                {getStatusText(op.status)}
              </StatusBadge>
            </div>
            <div className="text-sm text-muted-foreground mt-1">
              {op.action}
            </div>
          </div>
        </div>
      ))}
    </div>
  )
}
```

## 状态流转规则

根据 V3 需求文档，状态流转规则如下：

```
待审核 → 审核中 → 已通过 → 待审批
                  ↘ 已驳回 → 待补件 → 审核中
```

### 关键流转点

1. **进入审核页面**: `待审核` → `审核中`
2. **审核打回**: `审核中` → `待补件`
3. **补件提交**: `待补件` → `待审核`
4. **审核通过**: `审核中` → `待审批`
5. **审批拒绝**: `审批中` → `已拒绝`

## 无障碍性

### 色彩对比度

所有状态徽章均遵循 WCAG 2.1 AA 标准：

- Light Mode: 对比度 ≥ 4.5:1
- Dark Mode: 对比度 ≥ 4.5:1

### 键盘导航

徽章支持焦点样式：

```css
focus:outline-none
focus:ring-2
focus:ring-ring
focus:ring-offset-2
```

### 屏幕阅读器

徽章使用语义化的 HTML 元素（`<div>`），建议配合 `aria-label` 使用：

```tsx
<div
  role="status"
  aria-label="状态：待审核"
>
  <StatusBadge status="pending">待审核</StatusBadge>
</div>
```

## 最佳实践

### ✅ 推荐做法

1. **使用工具函数映射业务状态**
   ```tsx
   // ✅ 推荐
   <StatusBadge status={mapApplicationStatusToBadge(app.status)}>
     {getStatusText(app.status)}
   </StatusBadge>
   ```

2. **在表格中使用小尺寸徽章**
   ```tsx
   // ✅ 推荐
   <StatusBadge status={...} size="sm">
     待审核
   </StatusBadge>
   ```

3. **为重要状态显示图标**
   ```tsx
   // ✅ 推荐
   <StatusBadge status="processing" showIcon>
     审核中
   </StatusBadge>
   ```

### ❌ 不推荐做法

1. **不要硬编码状态文本**
   ```tsx
   // ❌ 不推荐
   <StatusBadge status="pending">待审核</StatusBadge>

   // ✅ 推荐
   <StatusBadge status={mapApplicationStatusToBadge(status)}>
     {getStatusText(status)}
   </StatusBadge>
   ```

2. **不要混用不同尺寸的徽章（同一场景）**
   ```tsx
   // ❌ 不推荐
   <StatusBadge status="pending" size="sm">小</StatusBadge>
   <StatusBadge status="success" size="lg">大</StatusBadge>
   ```

3. **不要过度使用图标**
   ```tsx
   // ❌ 不推荐：所有状态都显示图标
   <StatusBadge status="submitted" showIcon>待提交</StatusBadge>

   // ✅ 推荐：仅在重要状态显示图标
   <StatusBadge status="processing" showIcon>审核中</StatusBadge>
   ```

## 性能优化

1. **避免重复创建图标**: 使用 React.memo 或将图标提取为常量
2. **使用 CSS 变量**: 颜色通过 CSS 变量定义，支持运行时切换
3. **轻量级依赖**: 仅依赖 `class-variance-authority` 和 `clsx`

## 测试

### 组件测试

```tsx
import { render, screen } from "@testing-library/react"
import { StatusBadge } from "@/components/shared/StatusBadge"

describe("StatusBadge", () => {
  it("renders with correct status", () => {
    render(<StatusBadge status="pending">待审核</StatusBadge>)
    expect(screen.getByText("待审核")).toBeInTheDocument()
  })

  it("applies correct color classes", () => {
    const { container } = render(
      <StatusBadge status="success">已通过</StatusBadge>
    )
    expect(container.firstChild).toHaveClass("bg-success-50")
  })

  it("shows icon when showIcon is true", () => {
    const { container } = render(
      <StatusBadge status="processing" showIcon>审核中</StatusBadge>
    )
    expect(container.querySelector("svg")).toBeInTheDocument()
  })
})
```

### 工具函数测试

```tsx
import {
  mapApplicationStatusToBadge,
  getStatusText,
  ApplicationStatus,
} from "@/components/shared/StatusBadge.utils"

describe("StatusBadge utils", () => {
  it("maps application status to badge status", () => {
    expect(mapApplicationStatusToBadge(ApplicationStatus.PENDING_REVIEW))
      .toBe("pending")
    expect(mapApplicationStatusToBadge(ApplicationStatus.APPROVED))
      .toBe("success")
  })

  it("returns correct status text", () => {
    expect(getStatusText(ApplicationStatus.PENDING_REVIEW))
      .toBe("待审核")
    expect(getStatusText(ApplicationStatus.APPROVED))
      .toBe("已批准")
  })
})
```

## 相关文档

- [设计系统 MASTER.md](../../../design-system/MASTER.md) - 完整设计规范
- [需求文档 V3](../../../docs/需求讨论/智能信贷审核需求V3.md) - 业务需求
- [Tailwind CSS 文档](https://tailwindcss.com/) - 样式框架

## 更新日志

| 版本 | 日期 | 更新内容 |
|------|------|----------|
| 1.0.0 | 2026-01-27 | 初始版本 - 完整的状态徽章组件 |
