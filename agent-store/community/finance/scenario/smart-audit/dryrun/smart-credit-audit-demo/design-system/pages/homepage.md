# 首页设计规范 (Homepage Design Specification)

> **版本**: 1.0
> **更新日期**: 2026-01-27
> **页面路径**: `/` (app/page.tsx)
> **页面定位**: 产品总览门户页，面向演示观众展示系统全貌

---

## 1. 页面概述

### 1.1 设计目标

首页作为**产品总览门户页**，需在5秒内让观众理解：
- **系统做什么** — 通过业务流程可视化展示
- **系统牛在哪** — 通过四大亮点量化呈现
- **谁来用这个系统** — 通过角色入口卡片展示
- **能获得什么价值** — 通过数据指标量化呈现

### 1.2 目标受众

| 用户类型 | 特征 | 设计考量 |
|---------|------|---------|
| 客户方领导 | 决策者，关注业务价值 | 突出量化指标，减少技术术语 |
| 技术评审 | 关注技术架构 | 展示AI能力，模块化设计 |
| 演示观看者 | 初次接触系统 | 清晰的视觉引导，快速理解 |

### 1.3 页面信息架构

```
首页 (/)
├── 顶部导航栏 (NavigationHeader)
│   ├── Logo + 系统名称
│   ├── 帮助中心链接
│   └── 系统管理员标识
├── 标题区 (TitleSection)
│   ├── 主标题
│   ├── 副标题
│   └── Tab筛选器
├── T字形流程亮点区 (FlowHighlights)
│   ├── 规则提取卡片 (顶部)
│   └── 主流程卡片 (材料录入 → 智能解析 → 智能审核)
└── 系统卡片区 (SystemCards)
    ├── 客户经理工作台
    ├── 审核专员工作台
    ├── 业务专家工作台
    ├── 智能体平台
    └── 后台管理
```

---

## 2. 页面整体布局

### 2.1 视口配置

```css
/* 页面视口 */
min-height: 100vh;
background-color: hsl(var(--background));  /* #F8FAFC (gray-50) */
```

### 2.2 内容容器

```css
/* 主内容区域 */
.main-container {
  max-width: 1280px;           /* max-w-7xl */
  margin: 0 auto;              /* 水平居中 */
  padding: 0 16px;             /* px-4 */
}

/* 响应式内边距 */
@media (min-width: 640px) {
  .main-container { padding: 0 24px; }   /* sm:px-6 */
}
@media (min-width: 1024px) {
  .main-container { padding: 0 32px; }   /* lg:px-8 */
}
```

### 2.3 垂直间距系统

| 区块间距 | 值 | Tailwind | 用途 |
|---------|-----|---------|------|
| 区块间距 | 48px | `mb-12` | 大区块之间 |
| 组件间距 | 24px | `mb-6` | 组件之间 |
| 元素间距 | 16px | `mb-4` | 元素之间 |
| 紧凑间距 | 8px | `mb-2` | 相关元素 |

---

## 3. 顶部导航栏 (NavigationHeader)

### 3.1 整体规格

```
┌────────────────────────────────────────────────────────────────────────────┐
│ [Logo] 智审 智能信贷审核系统        │      帮助中心      │  👤 系统管理员 ▼ │
└────────────────────────────────────────────────────────────────────────────┘
   ← 左侧区域 →                        ← 中间区域 →         ← 右侧区域 →
```

### 3.2 容器样式

```tsx
// 导航栏容器
<header className="sticky top-0 z-50 w-full
                   border-b border-border
                   bg-background/95 backdrop-blur
                   supports-[backdrop-filter]:bg-background/60">
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 定位 | `sticky top-0` | 滚动时固定在顶部 |
| 层级 | `z-50` | 确保在最上层 |
| 高度 | `h-16` (64px) | 标准导航高度 |
| 背景 | `bg-background/95` | 95%透明度 + 毛玻璃效果 |
| 下边框 | `border-b border-border` | 1px 浅灰分隔线 |
| 内边距 | `px-6` (24px) | 水平内边距 |

### 3.3 左侧区域 - Logo + 系统名称

```tsx
<div className="flex items-center gap-3">
  {/* Logo */}
  <div className="flex h-10 w-10 items-center justify-center
                  rounded-lg
                  bg-gradient-to-br from-primary to-primary/80
                  text-primary-foreground shadow-sm">
    <span className="font-bold text-base">智审</span>
  </div>

  {/* 系统名称 */}
  <h1 className="text-xl font-bold text-foreground tracking-tight">
    智能信贷审核系统
  </h1>
</div>
```

#### Logo 规格

| 属性 | 值 | 说明 |
|-----|-----|------|
| 尺寸 | 40×40px | `h-10 w-10` |
| 圆角 | 8px | `rounded-lg` |
| 背景 | 渐变蓝色 | `bg-gradient-to-br from-primary to-primary/80` |
| 文字 | "智审" | `font-bold text-base` (16px, 700) |
| 文字颜色 | 白色 | `text-primary-foreground` |
| 阴影 | 轻微 | `shadow-sm` |

#### 系统名称规格

| 属性 | 值 | 说明 |
|-----|-----|------|
| 字体大小 | 20px | `text-xl` |
| 字重 | 700 | `font-bold` |
| 颜色 | `text-foreground` | #0F172A (深灰) |
| 字间距 | -0.025em | `tracking-tight` |

### 3.4 中间区域 - 帮助中心

```tsx
<a href="/help"
   className="text-sm font-medium text-muted-foreground
              hover:text-foreground
              transition-colors duration-200
              cursor-pointer">
  帮助中心
</a>
```

| 属性 | 值 | 状态 |
|-----|-----|------|
| 字体大小 | 14px | `text-sm` |
| 字重 | 500 | `font-medium` |
| 默认颜色 | `text-muted-foreground` | #64748B |
| Hover颜色 | `text-foreground` | #0F172A |
| 过渡 | 200ms | `transition-colors duration-200` |

### 3.5 右侧区域 - 系统管理员

```tsx
<div className="flex items-center gap-2 cursor-pointer
                hover:bg-muted/50 rounded-lg px-3 py-2
                transition-colors duration-200">
  {/* 头像 */}
  <div className="h-8 w-8 rounded-full bg-primary/10
                  flex items-center justify-center">
    <UserIcon className="h-4 w-4 text-primary" />
  </div>

  {/* 名称 */}
  <span className="text-sm font-medium text-foreground">
    系统管理员
  </span>

  {/* 下拉箭头 */}
  <ChevronDownIcon className="h-4 w-4 text-muted-foreground" />
</div>
```

#### 头像规格

| 属性 | 值 | 说明 |
|-----|-----|------|
| 尺寸 | 32×32px | `h-8 w-8` |
| 形状 | 圆形 | `rounded-full` |
| 背景 | `bg-primary/10` | 浅蓝色 |
| 图标尺寸 | 16×16px | `h-4 w-4` |

#### 交互状态

| 状态 | 样式 |
|-----|------|
| 默认 | 透明背景 |
| Hover | `bg-muted/50` (50%透明度浅灰) |
| 过渡 | `duration-200` |

---

## 4. 标题区 (TitleSection)

### 4.1 整体布局

```
┌────────────────────────────────────────────────────────────────────────────┐
│                                                                            │
│                     智能信贷审核系统导航中心                                  │
│          AI驱动的全流程信贷审核，覆盖录入、解析、审核全链路                    │
│                                                                            │
│            [全部系统]  [前台系统]  [中台系统]  [后台系统]                     │
│                                                                            │
└────────────────────────────────────────────────────────────────────────────┘
```

### 4.2 容器样式

```tsx
<section className="text-center py-12">
  {/* 内容 */}
</section>
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 对齐 | `text-center` | 所有内容居中 |
| 垂直内边距 | 48px | `py-12` |

### 4.3 主标题

```tsx
<h1 className="text-3xl font-bold text-foreground tracking-tight mb-3">
  智能信贷审核系统导航中心
</h1>
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 字体大小 | 30px | `text-3xl` |
| 字重 | 700 | `font-bold` |
| 颜色 | `text-foreground` | #0F172A |
| 字间距 | -0.025em | `tracking-tight` |
| 下边距 | 12px | `mb-3` |

### 4.4 副标题

```tsx
<p className="text-base text-muted-foreground mb-8">
  AI驱动的全流程信贷审核，覆盖录入、解析、审核全链路
</p>
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 字体大小 | 16px | `text-base` |
| 颜色 | `text-muted-foreground` | #64748B |
| 下边距 | 32px | `mb-8` |

### 4.5 Tab 筛选器

```tsx
<div className="flex justify-center gap-2">
  {tabs.map((tab) => (
    <button
      key={tab.id}
      className={cn(
        "px-4 py-2 rounded-lg text-sm font-medium transition-all duration-200",
        activeTab === tab.id
          ? "bg-primary text-primary-foreground shadow-sm"
          : "bg-muted text-muted-foreground hover:bg-muted/80 hover:text-foreground"
      )}
      onClick={() => setActiveTab(tab.id)}
    >
      {tab.label}
    </button>
  ))}
</div>
```

#### Tab 数据结构

```typescript
const tabs = [
  { id: 'all', label: '全部系统' },
  { id: 'frontend', label: '前台系统' },
  { id: 'midend', label: '中台系统' },
  { id: 'backend', label: '后台系统' },
];
```

#### Tab 样式规格

| 状态 | 背景 | 文字颜色 | 其他 |
|-----|------|---------|------|
| 未选中-默认 | `bg-muted` (#F1F5F9) | `text-muted-foreground` (#64748B) | - |
| 未选中-Hover | `bg-muted/80` | `text-foreground` (#0F172A) | - |
| 选中 | `bg-primary` (#3B82F6) | `text-primary-foreground` (白色) | `shadow-sm` |

| 属性 | 值 | 说明 |
|-----|-----|------|
| 水平内边距 | 16px | `px-4` |
| 垂直内边距 | 8px | `py-2` |
| 圆角 | 8px | `rounded-lg` |
| 字体大小 | 14px | `text-sm` |
| 字重 | 500 | `font-medium` |
| 间距 | 8px | `gap-2` |
| 过渡 | 200ms | `transition-all duration-200` |

#### Tab 筛选逻辑

| Tab ID | 显示卡片 |
|--------|---------|
| `all` | 全部5张卡片 |
| `frontend` | 客户经理、审核专员、业务专家（3张） |
| `midend` | 智能体平台（1张） |
| `backend` | 后台管理（1张） |

---

## 5. T字形流程亮点区 (FlowHighlights)

### 5.1 整体布局

```
                                           ┌─────────────────┐
                                           │    规则提取      │
                                           │  自动规则生成    │
                                           │ 规则上线：周→小时 │
                                           └────────┬────────┘
                                                    │ 箭头
                                                    ▼
  ┌─────────────────┐    →    ┌─────────────────┐    →    ┌─────────────────┐
  │    材料录入      │         │    智能解析      │         │    智能审核      │
  │    录审一体      │         │   OCR + 大模型   │         │    AI 防遗漏     │
  │  打回率 50%→0   │         │  比对效率 10倍+  │         │  审批 5单→30单  │
  └─────────────────┘         └─────────────────┘         └─────────────────┘
```

### 5.2 容器布局

```tsx
<section className="mb-12">
  {/* 规则提取卡片 - 位于智能审核正上方 */}
  <div className="flex justify-end mb-4 pr-[calc(16.67%-8px)]">
    {/* pr 值计算：1/6 宽度 - 箭头偏移，使规则提取卡片与智能审核对齐 */}
    <RuleExtractionCard />
  </div>

  {/* 垂直箭头 */}
  <div className="flex justify-end mb-4 pr-[calc(16.67%+60px)]">
    <ArrowDown className="h-6 w-6 text-primary" />
  </div>

  {/* 主流程三卡片 */}
  <div className="flex items-center justify-center gap-6">
    <FlowCard step="材料录入" highlight="录审一体" value="打回率 50%→0" />
    <ArrowRight className="h-6 w-6 text-primary flex-shrink-0" />
    <FlowCard step="智能解析" highlight="OCR + 大模型" value="比对效率 10倍+" />
    <ArrowRight className="h-6 w-6 text-primary flex-shrink-0" />
    <FlowCard step="智能审核" highlight="AI 防遗漏" value="审批 5单→30单/天" />
  </div>
</section>
```

### 5.3 流程卡片 (FlowCard) 规格

```tsx
<div className="bg-primary-50 border border-primary-100 rounded-xl
                px-6 py-5 min-w-[200px] max-w-[240px]
                transition-shadow duration-200 hover:shadow-md">
  {/* 步骤名称 */}
  <h3 className="text-lg font-semibold text-foreground mb-2">
    {step}
  </h3>

  {/* 亮点名称 */}
  <p className="text-sm font-medium text-primary mb-1">
    {highlight}
  </p>

  {/* 量化价值 */}
  <p className="text-sm text-muted-foreground">
    {value}
  </p>
</div>
```

#### 卡片样式规格

| 属性 | 值 | 说明 |
|-----|-----|------|
| 背景色 | `bg-primary-50` | #EFF6FF (浅蓝) |
| 边框 | `border border-primary-100` | #DBEAFE (浅蓝边框) |
| 圆角 | 12px | `rounded-xl` |
| 内边距 | 24px × 20px | `px-6 py-5` |
| 最小宽度 | 200px | `min-w-[200px]` |
| 最大宽度 | 240px | `max-w-[240px]` |

#### 文字规格

| 元素 | 字体大小 | 字重 | 颜色 | Tailwind |
|-----|---------|-----|------|----------|
| 步骤名称 | 18px | 600 | `text-foreground` | `text-lg font-semibold` |
| 亮点名称 | 14px | 500 | `text-primary` (#3B82F6) | `text-sm font-medium` |
| 量化价值 | 14px | 400 | `text-muted-foreground` | `text-sm` |

#### 交互状态

| 状态 | 效果 |
|-----|------|
| 默认 | 无阴影 |
| Hover | `shadow-md` (轻微阴影，增强层次感) |
| 过渡 | `duration-200` |
| 点击 | 不可点击（纯展示） |

### 5.4 箭头规格

#### 水平箭头 (→)

```tsx
<ArrowRight className="h-6 w-6 text-primary flex-shrink-0" />
```

| 属性 | 值 |
|-----|-----|
| 尺寸 | 24×24px |
| 颜色 | `text-primary` (#3B82F6) |
| 图标来源 | Lucide Icons (ArrowRight) |
| 不压缩 | `flex-shrink-0` |

#### 垂直箭头 (↓)

```tsx
<ArrowDown className="h-6 w-6 text-primary" />
```

| 属性 | 值 |
|-----|-----|
| 尺寸 | 24×24px |
| 颜色 | `text-primary` (#3B82F6) |
| 图标来源 | Lucide Icons (ArrowDown) |

### 5.5 四大亮点数据

| 流程节点 | 亮点名称 | 量化价值 | 颜色主题 |
|---------|---------|---------|---------|
| 材料录入 | 录审一体 | 打回率 50%→0 | 蓝色系 |
| 智能解析 | OCR + 大模型 | 比对效率 10倍+ | 蓝色系 |
| 智能审核 | AI 防遗漏 | 审批 5单→30单/天 | 蓝色系 |
| 规则提取 | 自动规则生成 | 规则上线：周→小时 | 蓝色系 |

---

## 6. 系统卡片区 (SystemCards)

### 6.1 整体布局

```tsx
<section className="pb-12">
  <div className="grid grid-cols-1 md:grid-cols-3 lg:grid-cols-5 gap-6">
    {filteredCards.map((card) => (
      <SystemCard key={card.id} {...card} />
    ))}
  </div>
</section>
```

#### 响应式网格

| 断点 | 列数 | Tailwind |
|-----|------|----------|
| 默认 (< 768px) | 1列 | `grid-cols-1` |
| md (≥ 768px) | 3列 | `md:grid-cols-3` |
| lg (≥ 1024px) | 5列 | `lg:grid-cols-5` |

| 属性 | 值 | 说明 |
|-----|-----|------|
| 间距 | 24px | `gap-6` |
| 下内边距 | 48px | `pb-12` |

### 6.2 系统卡片 (SystemCard) 结构

```
┌─────────────────────────────────┐
│  [图标]  客户经理工作台           │  ← 标题行
│          [前台系统]              │  ← 标签
│                                 │
│  材料录入时即完成智能校验，问题   │  ← 描述（2-3行）
│  当场发现、当场解决。打回率从     │
│  50%降至接近0...                │
│                                 │
│         [  进入系统  ]           │  ← 按钮
└─────────────────────────────────┘
```

### 6.3 卡片容器样式

```tsx
<div className="bg-card border border-border rounded-xl p-6
                flex flex-col h-full
                transition-all duration-200
                hover:shadow-lg hover:border-primary/30
                cursor-pointer">
  {/* 卡片内容 */}
</div>
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 背景 | `bg-card` | 白色 (#FFFFFF) |
| 边框 | `border border-border` | 1px 浅灰 (#E2E8F0) |
| 圆角 | 12px | `rounded-xl` |
| 内边距 | 24px | `p-6` |
| 高度 | 自适应等高 | `h-full` |
| 布局 | 垂直弹性 | `flex flex-col` |

#### 卡片交互状态

| 状态 | 边框 | 阴影 | 光标 |
|-----|------|------|------|
| 默认 | `border-border` | 无 | - |
| Hover | `border-primary/30` | `shadow-lg` | `cursor-pointer` |
| 过渡 | - | `duration-200` | - |

### 6.4 卡片头部（图标 + 标题 + 标签）

```tsx
<div className="flex items-start gap-4 mb-4">
  {/* 图标容器 */}
  <div className={cn(
    "h-12 w-12 rounded-xl flex items-center justify-center flex-shrink-0",
    iconBgColor  // 根据角色不同
  )}>
    <IconComponent className="h-6 w-6 text-white" />
  </div>

  {/* 标题 + 标签 */}
  <div className="flex-1 min-w-0">
    <h3 className="text-lg font-semibold text-foreground leading-tight">
      {title}
    </h3>
    <Badge className={cn("mt-1", badgeColor)}>
      {systemType}
    </Badge>
  </div>
</div>
```

#### 图标容器规格

| 属性 | 值 | 说明 |
|-----|-----|------|
| 尺寸 | 48×48px | `h-12 w-12` |
| 圆角 | 12px | `rounded-xl` |
| 图标尺寸 | 24×24px | `h-6 w-6` |
| 图标颜色 | 白色 | `text-white` |

#### 图标背景色 (按角色)

| 角色 | 背景色 | Tailwind |
|-----|--------|----------|
| 客户经理 | 蓝色 | `bg-blue-500` |
| 审核专员 | 绿色 | `bg-emerald-500` |
| 业务专家 | 紫色 | `bg-purple-500` |
| 智能体平台 | 青色 | `bg-cyan-500` |
| 后台管理 | 灰色 | `bg-gray-400` |

#### 图标选择 (Lucide Icons)

| 角色 | 图标 | 图标名 |
|-----|------|--------|
| 客户经理 | 用户上传 | `UserPlus` |
| 审核专员 | 检查清单 | `ClipboardCheck` |
| 业务专家 | 设置齿轮 | `Settings` |
| 智能体平台 | 机器人 | `Bot` |
| 后台管理 | 工具扳手 | `Wrench` |

#### 标题规格

| 属性 | 值 | 说明 |
|-----|-----|------|
| 字体大小 | 18px | `text-lg` |
| 字重 | 600 | `font-semibold` |
| 颜色 | `text-foreground` | #0F172A |
| 行高 | 紧凑 | `leading-tight` |

### 6.5 标签 (Badge) 规格

```tsx
<Badge className={cn(
  "text-xs font-medium px-2 py-0.5 rounded-full",
  badgeColor
)}>
  {systemType}
</Badge>
```

#### 标签颜色映射

| 系统类型 | 背景色 | 文字颜色 | Tailwind |
|---------|--------|---------|----------|
| 前台系统 | `bg-blue-100` | `text-blue-700` | `bg-blue-100 text-blue-700` |
| 中台系统 | `bg-purple-100` | `text-purple-700` | `bg-purple-100 text-purple-700` |
| 后台系统 | `bg-gray-100` | `text-gray-700` | `bg-gray-100 text-gray-700` |

#### 标签样式

| 属性 | 值 | 说明 |
|-----|-----|------|
| 字体大小 | 12px | `text-xs` |
| 字重 | 500 | `font-medium` |
| 水平内边距 | 8px | `px-2` |
| 垂直内边距 | 2px | `py-0.5` |
| 圆角 | 全圆 | `rounded-full` |
| 上边距 | 4px | `mt-1` |

### 6.6 描述文本

```tsx
<p className="text-sm text-muted-foreground leading-relaxed flex-1 mb-4">
  {description}
</p>
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 字体大小 | 14px | `text-sm` |
| 颜色 | `text-muted-foreground` | #64748B |
| 行高 | 1.625 | `leading-relaxed` |
| 伸展 | `flex-1` | 填充剩余空间 |
| 下边距 | 16px | `mb-4` |
| 行数 | 2-3行 | 通过内容控制 |

### 6.7 操作按钮

```tsx
<Button
  className={cn(
    "w-full",
    disabled
      ? "bg-muted text-muted-foreground cursor-not-allowed"
      : "bg-primary hover:bg-primary-hover text-primary-foreground"
  )}
  disabled={disabled}
  onClick={handleClick}
>
  {disabled ? "待开放" : "进入系统"}
</Button>
```

#### 按钮样式

| 状态 | 背景 | 文字 | 光标 |
|-----|------|------|------|
| 可用-默认 | `bg-primary` (#3B82F6) | 白色 | `pointer` |
| 可用-Hover | `bg-primary-hover` (#2563EB) | 白色 | `pointer` |
| 禁用 | `bg-muted` (#F1F5F9) | `text-muted-foreground` (#64748B) | `not-allowed` |

| 属性 | 值 | 说明 |
|-----|-----|------|
| 宽度 | 100% | `w-full` |
| 高度 | 40px | 默认按钮高度 |
| 圆角 | 8px | `rounded-lg` (继承自Button组件) |
| 字体大小 | 14px | `text-sm` |
| 字重 | 500 | `font-medium` |

### 6.8 五张卡片数据

```typescript
const systemCards = [
  {
    id: 'customer-manager',
    title: '客户经理工作台',
    systemType: '前台系统',
    systemTypeId: 'frontend',
    icon: 'UserPlus',
    iconBg: 'bg-blue-500',
    badgeColor: 'bg-blue-100 text-blue-700',
    description: '材料录入时即完成智能校验，问题当场发现、当场解决。打回率从50%降至接近0，客户不再因等待而流失。',
    route: '/material-upload',
    roleSwitch: 'MJU',
    disabled: false,
  },
  {
    id: 'review-specialist',
    title: '审核专员工作台',
    systemType: '前台系统',
    systemTypeId: 'frontend',
    icon: 'ClipboardCheck',
    iconBg: 'bg-emerald-500',
    badgeColor: 'bg-blue-100 text-blue-700',
    description: 'AI自动审核全部规则，杜绝遗漏，效率从每天5单提升至30单/天，审核质量与效率双提升。',
    route: '/material-review',
    roleSwitch: 'YHN',
    disabled: false,
  },
  {
    id: 'business-expert',
    title: '业务专家工作台',
    systemType: '前台系统',
    systemTypeId: 'frontend',
    icon: 'Settings',
    iconBg: 'bg-purple-500',
    badgeColor: 'bg-blue-100 text-blue-700',
    description: '新政策自动提取规则，一键实时上线，规则上线周期从周级别缩短至小时级别。',
    route: '/rules',
    roleSwitch: '员工甲',
    disabled: false,
  },
  {
    id: 'agent-platform',
    title: '智能体平台',
    systemType: '中台系统',
    systemTypeId: 'midend',
    icon: 'Bot',
    iconBg: 'bg-cyan-500',
    badgeColor: 'bg-purple-100 text-purple-700',
    description: 'AI业务处理引擎，多模态大模型驱动，提供OCR解析、规则校验、智能问答等核心能力。',
    route: null,  // 外链
    externalUrl: '__YOUR_BASE_URL__',
    roleSwitch: null,
    disabled: false,
  },
  {
    id: 'admin',
    title: '后台管理',
    systemType: '后台系统',
    systemTypeId: 'backend',
    icon: 'Wrench',
    iconBg: 'bg-gray-400',
    badgeColor: 'bg-gray-100 text-gray-700',
    description: '系统配置与运维管理，包括用户权限、系统参数、日志审计等功能。',
    route: '/admin',
    roleSwitch: null,
    disabled: true,  // 禁用状态
  },
];
```

### 6.9 点击行为

```typescript
const handleCardClick = (card: SystemCard) => {
  if (card.disabled) return;

  // 1. 如果有角色切换，先切换角色
  if (card.roleSwitch) {
    switchRole(card.roleSwitch);  // 调用 RoleSwitcher 的切换逻辑
  }

  // 2. 跳转
  if (card.externalUrl) {
    // 外链：新窗口打开
    window.open(card.externalUrl, '_blank', 'noopener,noreferrer');
  } else if (card.route) {
    // 内部路由：使用 Next.js router
    router.push(card.route);
  }
};
```

| 卡片 | 点击行为 |
|-----|---------|
| 客户经理工作台 | 切换角色为"MJU" → 跳转 `/material-upload` |
| 审核专员工作台 | 切换角色为"YHN" → 跳转 `/material-review` |
| 业务专家工作台 | 切换角色为"员工甲" → 跳转 `/rules` |
| 智能体平台 | 新窗口打开 智能体平台 URL |
| 后台管理 | 无响应（按钮禁用） |

---

## 7. 响应式设计

### 7.1 断点规格

| 断点名 | 宽度 | 主要变化 |
|-------|------|---------|
| 默认 | < 640px | 单列布局，堆叠显示 |
| sm | ≥ 640px | 轻微调整 |
| md | ≥ 768px | 3列卡片网格 |
| lg | ≥ 1024px | 5列卡片网格，完整布局 |
| xl | ≥ 1280px | 最大宽度限制 |

### 7.2 导航栏响应式

```tsx
// 移动端：隐藏帮助中心，简化布局
<header>
  {/* Logo + 名称 */}
  <div className="flex items-center gap-2 sm:gap-3">
    <div className="h-8 w-8 sm:h-10 sm:w-10 ...">
      <span className="text-sm sm:text-base">智审</span>
    </div>
    <h1 className="text-lg sm:text-xl ...">
      智能信贷审核系统
    </h1>
  </div>

  {/* 帮助中心 - 仅桌面显示 */}
  <a className="hidden md:block ...">帮助中心</a>

  {/* 用户信息 */}
  <div className="...">
    <span className="hidden sm:inline ...">系统管理员</span>
    {/* 移动端只显示头像 */}
  </div>
</header>
```

### 7.3 标题区响应式

```tsx
<h1 className="text-2xl sm:text-3xl ...">
  智能信贷审核系统导航中心
</h1>

<p className="text-sm sm:text-base ...">
  AI驱动的全流程信贷审核...
</p>

{/* Tab - 移动端可横向滚动 */}
<div className="flex gap-2 overflow-x-auto pb-2 sm:overflow-visible sm:justify-center">
  {tabs.map(...)}
</div>
```

### 7.4 流程亮点区响应式

```tsx
{/* 移动端：垂直堆叠 */}
<div className="flex flex-col lg:flex-row items-center justify-center gap-4 lg:gap-6">
  {/* 规则提取卡片 - 移动端在最上方 */}
  <FlowCard className="order-first lg:order-none lg:absolute lg:top-0 lg:right-[16.67%]" />

  {/* 主流程 */}
  <FlowCard step="材料录入" />
  <ArrowDown className="lg:hidden" />  {/* 移动端显示向下箭头 */}
  <ArrowRight className="hidden lg:block" />  {/* 桌面端显示向右箭头 */}
  <FlowCard step="智能解析" />
  ...
</div>
```

### 7.5 卡片区响应式

```tsx
<div className="grid grid-cols-1 sm:grid-cols-2 md:grid-cols-3 lg:grid-cols-5 gap-4 sm:gap-6">
  {cards.map(...)}
</div>
```

---

## 8. 动画与过渡

### 8.1 全局过渡配置

```css
/* 默认过渡时长 */
--transition-fast: 150ms;    /* 微交互 */
--transition-normal: 200ms;  /* 标准交互 */
--transition-slow: 300ms;    /* 复杂动画 */

/* 缓动函数 */
--ease-default: ease-in-out;
```

### 8.2 各元素过渡

| 元素 | 触发 | 属性 | 时长 |
|-----|------|------|------|
| Tab按钮 | Hover/Click | `background-color`, `color` | 200ms |
| 流程卡片 | Hover | `box-shadow` | 200ms |
| 系统卡片 | Hover | `box-shadow`, `border-color` | 200ms |
| 主按钮 | Hover | `background-color` | 200ms |
| 导航链接 | Hover | `color` | 200ms |

### 8.3 页面加载动画（可选）

```tsx
// 使用 Framer Motion
<motion.div
  initial={{ opacity: 0, y: 20 }}
  animate={{ opacity: 1, y: 0 }}
  transition={{ duration: 0.3 }}
>
  {/* 内容 */}
</motion.div>
```

### 8.4 尊重用户偏好

```css
@media (prefers-reduced-motion: reduce) {
  * {
    animation-duration: 0.01ms !important;
    transition-duration: 0.01ms !important;
  }
}
```

---

## 9. 无障碍性 (Accessibility)

### 9.1 键盘导航

| 元素 | Tab顺序 | 快捷键 |
|-----|---------|--------|
| 帮助中心 | 1 | - |
| 系统管理员 | 2 | - |
| Tab筛选器 | 3-6 | 左右箭头切换 |
| 系统卡片按钮 | 7-11 | Enter 确认 |

### 9.2 Focus 状态

```css
/* 所有可交互元素 */
:focus-visible {
  outline: none;
  ring: 2px solid hsl(var(--primary));
  ring-offset: 2px;
}
```

### 9.3 ARIA 标签

```tsx
{/* Tab 筛选器 */}
<div role="tablist" aria-label="系统类型筛选">
  <button
    role="tab"
    aria-selected={activeTab === tab.id}
    aria-controls={`panel-${tab.id}`}
  >
    {tab.label}
  </button>
</div>

{/* 系统卡片 */}
<article aria-labelledby={`card-title-${card.id}`}>
  <h3 id={`card-title-${card.id}`}>{card.title}</h3>
</article>

{/* 禁用按钮 */}
<button disabled aria-disabled="true">
  待开放
</button>
```

### 9.4 颜色对比度

| 文本类型 | 前景色 | 背景色 | 对比度 | WCAG |
|---------|--------|--------|--------|------|
| 主标题 | #0F172A | #F8FAFC | 15.8:1 | AAA |
| 正文 | #64748B | #FFFFFF | 5.4:1 | AA |
| 主按钮 | #FFFFFF | #3B82F6 | 4.5:1 | AA |

---

## 10. 组件文件结构

```
components/
├── homepage/
│   ├── navigation-header.tsx      # 顶部导航栏
│   ├── title-section.tsx          # 标题区 + Tab
│   ├── flow-highlights.tsx        # T字形流程亮点区
│   ├── flow-card.tsx              # 流程卡片
│   ├── system-cards.tsx           # 系统卡片区容器
│   ├── system-card.tsx            # 单个系统卡片
│   └── index.ts                   # 导出所有组件
└── ...

app/
└── page.tsx                       # 首页入口
```

---

## 11. 状态管理

### 11.1 本地状态

```typescript
// 首页仅需管理 Tab 选中状态
const [activeTab, setActiveTab] = useState<string>('all');

// 根据 activeTab 筛选卡片
const filteredCards = useMemo(() => {
  if (activeTab === 'all') return systemCards;
  return systemCards.filter(card => card.systemTypeId === activeTab);
}, [activeTab]);
```

### 11.2 全局状态（角色切换）

```typescript
// 复用现有 RoleSwitcher 的状态管理
import { useRoleStore } from '@/store/role';

const { switchRole } = useRoleStore();
```

---

## 12. 性能优化

### 12.1 图片优化

- 使用 Lucide Icons（SVG），无需加载图片
- Logo 使用 CSS 渐变背景

### 12.2 代码分割

```typescript
// 卡片组件可按需加载（可选）
const SystemCard = dynamic(() => import('./system-card'), {
  loading: () => <CardSkeleton />
});
```

### 12.3 渲染优化

```typescript
// 使用 useMemo 缓存筛选结果
const filteredCards = useMemo(() => {
  return systemCards.filter(...);
}, [activeTab]);

// 使用 useCallback 缓存事件处理器
const handleTabChange = useCallback((tabId: string) => {
  setActiveTab(tabId);
}, []);
```

---

## 13. 测试检查清单

### 13.1 视觉测试

- [ ] 主标题居中显示
- [ ] Tab 按钮选中态正确高亮
- [ ] 流程卡片 T 字形布局正确
- [ ] 5张系统卡片等高排列
- [ ] 禁用按钮显示"待开放"

### 13.2 交互测试

- [ ] Tab 切换筛选卡片正确
- [ ] 卡片 Hover 有阴影效果
- [ ] 点击"进入系统"触发角色切换
- [ ] 点击后正确跳转到目标页面
- [ ] 智能体平台卡片新窗口打开外链
- [ ] 后台管理按钮不可点击

### 13.3 响应式测试

- [ ] 375px (iPhone SE) 单列显示
- [ ] 768px (iPad) 3列显示
- [ ] 1024px (桌面) 5列显示
- [ ] 1440px (大屏) 内容居中

### 13.4 无障碍测试

- [ ] 键盘可完整导航
- [ ] 屏幕阅读器正确朗读
- [ ] 颜色对比度符合 WCAG AA

---

## 14. 附录：完整代码示例

### 14.1 SystemCard 组件完整代码

```tsx
'use client';

import { useRouter } from 'next/navigation';
import { cn } from '@/lib/utils';
import { Button } from '@/components/ui/button';
import { Badge } from '@/components/ui/badge';
import {
  UserPlus, ClipboardCheck, Settings, Bot, Wrench
} from 'lucide-react';
import { useRoleStore } from '@/store/role';

const iconMap = {
  UserPlus, ClipboardCheck, Settings, Bot, Wrench
};

interface SystemCardProps {
  id: string;
  title: string;
  systemType: string;
  icon: keyof typeof iconMap;
  iconBg: string;
  badgeColor: string;
  description: string;
  route?: string | null;
  externalUrl?: string;
  roleSwitch?: string | null;
  disabled?: boolean;
}

export function SystemCard({
  id,
  title,
  systemType,
  icon,
  iconBg,
  badgeColor,
  description,
  route,
  externalUrl,
  roleSwitch,
  disabled = false,
}: SystemCardProps) {
  const router = useRouter();
  const { switchRole } = useRoleStore();
  const IconComponent = iconMap[icon];

  const handleClick = () => {
    if (disabled) return;

    // 角色切换
    if (roleSwitch) {
      switchRole(roleSwitch);
    }

    // 跳转
    if (externalUrl) {
      window.open(externalUrl, '_blank', 'noopener,noreferrer');
    } else if (route) {
      router.push(route);
    }
  };

  return (
    <article
      aria-labelledby={`card-title-${id}`}
      className={cn(
        "bg-card border border-border rounded-xl p-6",
        "flex flex-col h-full",
        "transition-all duration-200",
        !disabled && "hover:shadow-lg hover:border-primary/30 cursor-pointer"
      )}
    >
      {/* 头部：图标 + 标题 + 标签 */}
      <div className="flex items-start gap-4 mb-4">
        <div className={cn(
          "h-12 w-12 rounded-xl flex items-center justify-center flex-shrink-0",
          iconBg
        )}>
          <IconComponent className="h-6 w-6 text-white" />
        </div>

        <div className="flex-1 min-w-0">
          <h3
            id={`card-title-${id}`}
            className="text-lg font-semibold text-foreground leading-tight"
          >
            {title}
          </h3>
          <Badge className={cn("mt-1", badgeColor)}>
            {systemType}
          </Badge>
        </div>
      </div>

      {/* 描述 */}
      <p className="text-sm text-muted-foreground leading-relaxed flex-1 mb-4">
        {description}
      </p>

      {/* 按钮 */}
      <Button
        className={cn(
          "w-full",
          disabled
            ? "bg-muted text-muted-foreground cursor-not-allowed"
            : "bg-primary hover:bg-primary/90 text-primary-foreground"
        )}
        disabled={disabled}
        onClick={handleClick}
        aria-disabled={disabled}
      >
        {disabled ? "待开放" : "进入系统"}
      </Button>
    </article>
  );
}
```

---

**文档版本**: 1.0
**最后更新**: 2026-01-27
**负责人**: UI/UX 设计团队
