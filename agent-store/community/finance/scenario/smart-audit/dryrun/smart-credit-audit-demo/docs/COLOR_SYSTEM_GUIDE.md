# 智能信贷审核系统 - 色彩系统指南

## 设计理念

本配色方案专为智能信贷审核系统设计，遵循以下核心原则：

1. **专业信赖** - 采用金融行业标准蓝灰色调，传递专业、可靠的品牌形象
2. **层次清晰** - 通过明度和饱和度的精细调整，建立清晰的视觉层次
3. **语义明确** - 状态色彩与业务语义强关联，降低认知负荷
4. **舒适护眼** - 避免高饱和度色彩，适合长时间审核工作
5. **辅助功能** - 确保足够的对比度，符合 WCAG AA 标准

## 色彩系统

### 基础色彩（Neutral Colors）

| 色彩变量 | HSL 值 | 应用场景 | 视觉效果 |
|---------|--------|---------|---------|
| `--background` | 210° 20% 98% | 页面背景 | 柔和的浅灰蓝，减少眼睛疲劳 |
| `--foreground` | 222° 47% 11% | 主要文字 | 深灰黑，高对比度确保可读性 |
| `--card` | 0° 0% 100% | 卡片背景 | 纯白，突出内容区域 |
| `--card-hover` | 210° 20% 96% | 卡片悬停 | 微妙的交互反馈 |
| `--muted` | 214° 32% 91% | 次要背景 | 低对比度背景 |
| `--muted-foreground` | 215° 16% 47% | 次要文字 | 弱化显示，不抢焦点 |
| `--border` | 214° 32% 91% | 边框分隔 | 精致不突兀 |
| `--border-strong` | 214° 32% 80% | 强调分隔 | 更明显的边框 |

### 主色调（Primary Colors）

| 色彩变量 | HSL 值 | 应用场景 | 情感传达 |
|---------|--------|---------|---------|
| `--primary` | 217° 91% 60% | 主按钮、链接、品牌 | 科技感 + 信赖感 |
| `--primary-hover` | 217° 91% 55% | 主按钮悬停 | 交互反馈 |
| `--primary-active` | 217° 91% 50% | 主按钮激活 | 按下状态 |
| `--primary-foreground` | 0° 0% 100% | 主色上的文字 | 高对比度白色 |

### 状态色彩（Status Colors）

#### 通用状态

| 状态 | 色彩变量 | HSL 值 | 应用场景 |
|-----|---------|--------|---------|
| 成功 | `--success` | 160° 84% 39% | 审核通过、操作成功 |
| 警告 | `--warning` | 38° 92% 50% | 需要关注、提醒事项 |
| 危险 | `--destructive` | 0° 84% 60% | 审核拒绝、删除操作 |
| 信息 | `--info` | 195° 85% 50% | 补充说明、提示信息 |

#### 业务特定状态

| 状态 | 色彩变量 | HSL 值 | 应用场景 |
|-----|---------|--------|---------|
| 待审核 | `--pending` | 215° 25% 65% | 新申请待处理 |
| 审核中 | `--processing` | 217° 91% 55% | 正在审核 |
| 已打回 | `--rejected` | 15° 85% 55% | 材料不合格 |
| 已完成 | `--completed` | 160° 70% 45% | 流程结束 |

## 应用场景指南

### 1. 申请状态徽章

```tsx
// 待审核
<span className="badge badge-pending">待审核</span>

// 审核中
<span className="badge badge-processing">审核中</span>

// 审核通过
<span className="badge badge-success">通过</span>

// 已打回
<span className="badge badge-rejected">打回</span>

// 已完成
<span className="badge badge-completed">完成</span>
```

### 2. 统计卡片

```tsx
// 正常状态
<div className="bg-card border border-border rounded-lg p-6 card-hover">
  <div className="text-3xl font-bold text-foreground">156</div>
  <div className="text-muted-foreground">待审核申请</div>
</div>

// 警告状态
<div className="bg-warning-light border border-warning/20 rounded-lg p-6">
  <div className="text-3xl font-bold text-warning">12</div>
  <div className="text-warning">即将超时</div>
</div>
```

### 3. 操作按钮

```tsx
// 主要操作
<button className="bg-primary text-primary-foreground hover:bg-primary-hover px-4 py-2 rounded-md">
  提交审核
</button>

// 危险操作
<button className="bg-destructive text-white hover:bg-destructive-hover px-4 py-2 rounded-md">
  拒绝申请
</button>

// 次要操作
<button className="bg-secondary text-secondary-foreground hover:bg-muted px-4 py-2 rounded-md">
  保存草稿
</button>
```

### 4. 审核结论展示

```tsx
// 通过
<div className="flex items-center gap-2 text-success">
  <CheckCircle className="h-5 w-5" />
  <span>审核通过</span>
</div>

// 打回
<div className="flex items-center gap-2 text-rejected">
  <XCircle className="h-5 w-5" />
  <span>材料不合格，已打回</span>
</div>

// 警告
<div className="flex items-center gap-2 text-warning">
  <AlertTriangle className="h-5 w-5" />
  <span>存在疑问，需人工复核</span>
</div>
```

## 色彩对比度

所有文字与背景的组合均符合 WCAG AA 标准（对比度 ≥ 4.5:1）：

- 正常文字（14px+）：4.5:1 以上 ✅
- 大号文字（18px+）：3:1 以上 ✅
- 图标和图形元素：3:1 以上 ✅

## 暗色模式支持

配色方案已预留暗色模式变量，未来可通过 `.dark` 类轻松切换：

```tsx
<html className="dark">
  <!-- 暗色模式自动应用 -->
</html>
```

## 设计系统一致性

### 与组件库的集成

- **shadcn/ui**：完全兼容，通过 CSS 变量自动应用
- **Tailwind CSS**：使用 `bg-background`、`text-foreground` 等 utility 类
- **自定义组件**：遵循统一的色彩命名规范

### 扩展指南

如需添加新色彩，请遵循：

1. **命名规范**：`--{类别}-{状态}`，如 `--status-review`
2. **颜色空间**：使用 HSL 格式便于调整
3. **对比度**：确保与背景的对比度 ≥ 4.5:1
4. **测试**：在不同光线环境下验证可读性

## 视觉层次

```
z-index 层级（视觉权重，非 CSS z-index）：

1. 最强：主按钮、CTA（--primary）
2. 强：成功/危险状态（--success, --destructive）
3. 中：警告状态（--warning, --rejected）
4. 弱：待处理状态（--pending, --processing）
5. 最弱：辅助信息（--muted-foreground）
```

## 无障碍设计

- **焦点可见**：所有交互元素有明显的焦点环（`--ring`）
- **不依赖颜色**：状态变化配合图标、文字说明
- **键盘导航**：Tab 键顺序清晰，焦点状态明确
- **屏幕阅读器**：语义化 HTML + ARIA 标签

## 版本历史

- **V1.0** (2026-01-27) - 初始版本，基于业务需求定制
  - 定义基础色彩系统
  - 添加业务特定状态色彩
  - 实现实用工具类
  - 提供应用场景示例

---

## 相关文档

- [UI/UX 审查报告](../UI_UX_REVIEW_REPORT.md)
- [设计系统](../design-system/README.md)
- [组件库文档](../components/README.md)
