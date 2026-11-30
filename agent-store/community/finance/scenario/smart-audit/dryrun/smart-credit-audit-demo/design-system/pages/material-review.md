# 材料录入审核页设计规范 (Material Review Page Specification)

> **版本**: 1.0
> **更新日期**: 2026-01-28
> **页面路径**: `/material-review/[applicationNumber]`
> **页面定位**: 录审专员对申请材料进行OCR解析确认和完整性校验审核

---

## 1. 页面概述

### 1.1 设计目标

材料录入审核页是系统的核心功能页面，需要实现：
- **高效审核** — 三栏布局，信息一目了然
- **智能辅助** — AI自动解析结果、自动校验结论
- **问题定位** — 点击字段高亮源文档对应区域
- **流程闭环** — 支持审核通过或打回补件

### 1.2 目标用户

| 用户角色 | 主要任务 | 设计考量 |
|---------|---------|---------|
| 录审专员 | 审核材料完整性和准确性 | 高信息密度，快速操作 |
| 客户经理 | 查看审核结果（只读） | 明确的状态展示 |

### 1.3 页面信息架构

```
材料录入审核页 (/material-review/[applicationNumber])
├── 全局Header (复用layout)
│   └── 高度: 64px, position: sticky
├── 面包屑导航栏 (ApplicationHeader)
│   └── 高度: 56px
├── 三栏布局区域 (flex-1)
│   ├── 左栏 - 材料导航 (MaterialSidebar)
│   │   └── 宽度: 240px, 固定
│   ├── 中栏 - 源文档预览 (DocumentPreviewContainer)
│   │   └── 宽度: flex-1 (与右栏等宽)
│   └── 右栏 - Tab内容区 (MaterialTabs)
│       ├── Tab1: 录入解析结果 (OcrResultsPanel)
│       └── Tab2: 完整性校验结论 (ValidationPanel)
└── 底部操作栏 (ActionButtons)
    └── 高度: 72px, position: fixed
```

---

## 2. 页面整体布局

### 2.1 视口配置

```css
/* 页面固定布局（填满全屏） */
.page-container {
  position: fixed;
  top: 64px;      /* 全局Header高度 */
  left: 0;
  right: 0;
  bottom: 0;
  z-index: 45;
  display: flex;
  flex-direction: column;
}
```

### 2.2 垂直空间分配

| 区域 | 高度 | 说明 |
|-----|------|------|
| 全局Header | 64px (`h-16`) | 复用全局Header组件 |
| 面包屑导航栏 | 56px (`h-14`) | 包含返回链接和操作记录按钮 |
| 三栏主内容区 | `calc(100vh - 64px - 56px - 72px)` | 填充剩余空间 |
| 底部操作栏 | 72px | 固定在底部 |

### 2.3 水平空间分配

```
┌─────────────┬──────────────────────┬──────────────────────┐
│   左栏       │        中栏          │        右栏          │
│   240px     │       flex-1         │       flex-1         │
│   固定宽度   │   （与右栏等宽分配）   │   （与中栏等宽分配）   │
└─────────────┴──────────────────────┴──────────────────────┘
```

```tsx
<div className="flex flex-1 overflow-hidden">
  {/* 左栏 - 固定 240px */}
  <MaterialSidebar className="w-[240px] shrink-0" />

  {/* 中栏 - 弹性伸展 */}
  <DocumentPreviewContainer className="flex-1" />

  {/* 右栏 - 弹性伸展 */}
  <MaterialTabs className="flex-1" />
</div>
```

---

## 3. 面包屑导航栏 (ApplicationHeader)

### 3.1 整体规格

```
┌────────────────────────────────────────────────────────────────────────────┐
│  首页 > 材料录入审核 > 客户甲(CR0000000002)                      📋 操作记录  │
└────────────────────────────────────────────────────────────────────────────┘
```

### 3.2 容器样式

```tsx
<div className="h-14 flex items-center justify-between border-b border-gray-200 bg-white px-8 shrink-0">
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 高度 | 56px | `h-14` |
| 背景 | 白色 | `bg-white` |
| 下边框 | 1px `border-gray-200` | #E2E8F0 |
| 水平内边距 | 32px | `px-8` |
| 不压缩 | `shrink-0` | 保持高度固定 |

### 3.3 面包屑导航

```tsx
<div className="flex items-center gap-2 text-sm">
  <a href="/" className="text-blue-500 hover:text-blue-600 hover:underline">
    首页
  </a>
  <span className="text-gray-400">&gt;</span>
  <a href="/" className="text-blue-500 hover:text-blue-600 hover:underline">
    材料录入审核
  </a>
  <span className="text-gray-400">&gt;</span>
  <span className="text-gray-900 font-semibold">
    {applicantName}({applicationNumber})
  </span>
</div>
```

#### 面包屑样式规格

| 元素 | 字体大小 | 颜色 | 交互 |
|-----|---------|------|------|
| 链接项 | 14px | `text-blue-500` (#3B82F6) | Hover: `text-blue-600` + 下划线 |
| 分隔符 | 14px | `text-gray-400` (#9CA3AF) | 无交互 |
| 当前项 | 14px | `text-gray-900` (#0F172A) | 无交互，`font-semibold` |

### 3.4 操作记录按钮

```tsx
<button className="h-9 px-4 text-sm font-medium text-gray-700
                   bg-transparent border border-gray-300 rounded-md
                   hover:bg-gray-50 hover:border-gray-400 transition-all">
  📋 操作记录
</button>
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 高度 | 36px | `h-9` |
| 水平内边距 | 16px | `px-4` |
| 字体大小 | 14px | `text-sm` |
| 字重 | 500 | `font-medium` |
| 边框 | 1px `border-gray-300` | Hover: `border-gray-400` |
| 圆角 | 6px | `rounded-md` |

---

## 4. 左栏 - 材料导航 (MaterialSidebar)

### 4.1 整体规格

```
┌─────────────────────┐
│ 材料录入审核         │  ← 标题
│ ─────────────       │
│ 进度                 │
│ ███████░            │  ← 进度条
│ 7/8                 │
│ ─────────           │
│ ▼ 基础身份类         │  ← 可折叠分类
│   ✓ 身份证          │
│   ✓ 人脸校验        │
│   ○ 户口本          │
│ ▼ 还款能力类         │
│   ○ 银行流水 ←      │  ← 当前选中（高亮）
│   ✓ 收入证明        │
│   ...               │
│ ▷ 信用历史类         │  ← 折叠状态
│ ▷ 业务申请类         │
└─────────────────────┘
```

### 4.2 容器样式

```tsx
<nav className="w-[240px] shrink-0 bg-white border-r border-gray-200
                flex flex-col overflow-y-auto"
     aria-label="材料导航">
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 宽度 | 240px | 固定宽度 |
| 背景 | 白色 | `bg-white` |
| 右边框 | 1px `border-gray-200` | #E2E8F0 |
| 溢出 | `overflow-y-auto` | 内容超出时滚动 |

### 4.3 标题区

```tsx
<div className="px-4 pt-6 pb-4">
  <h2 className="text-lg font-semibold text-gray-900 mb-4">材料录入审核</h2>
  <div className="border-b-2 border-gray-200 mb-4" />
</div>
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 内边距 | `px-4 pt-6 pb-4` | 16px左右, 24px上, 16px下 |
| 标题字体 | 18px | `text-lg` |
| 标题字重 | 600 | `font-semibold` |
| 标题颜色 | `text-gray-900` | #0F172A |
| 分隔线 | 2px | `border-b-2 border-gray-200` |

### 4.4 进度条区域

```tsx
<div className="py-3">
  <div className="text-sm font-medium text-gray-500 mb-2">进度</div>
  <div className="w-full bg-gray-200 rounded h-2 overflow-hidden">
    <div
      className="bg-blue-500 h-2 rounded transition-all duration-300"
      style={{ width: `${(completed / total) * 100}%` }}
    />
  </div>
  <div className="text-base font-semibold text-blue-600 text-center mt-2">
    {completed}/{total}
  </div>
</div>
```

#### 进度条规格

| 元素 | 样式 |
|-----|------|
| 标签 | 14px, `text-gray-500`, `font-medium` |
| 进度条背景 | `bg-gray-200`, 高度 8px, `rounded` |
| 进度条填充 | `bg-blue-500` (#3B82F6) |
| 数字显示 | 16px, `font-semibold`, `text-blue-600` |
| 过渡动画 | `transition-all duration-300` |

### 4.5 材料分类列表

#### 分类标题

```tsx
<button className="w-full h-10 px-3 py-2 flex items-center gap-2
                   hover:bg-gray-50 text-sm font-semibold text-gray-700
                   rounded-md transition-colors">
  <span className="text-gray-500 text-xs w-3"
        style={{ transform: isExpanded ? 'rotate(0deg)' : 'rotate(-90deg)' }}>
    ▼
  </span>
  <span>{categoryName}</span>
</button>
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 高度 | 40px | `h-10` |
| 字体大小 | 14px | `text-sm` |
| 字重 | 600 | `font-semibold` |
| 颜色 | `text-gray-700` | #334155 |
| Hover | `bg-gray-50` | 浅灰背景 |
| 箭头动画 | `rotate(-90deg)` → `rotate(0deg)` | 折叠/展开 |

#### 材料类别数据

| 类别 | 包含材料 |
|-----|---------|
| 基础身份类 | 身份证、人脸校验、户口本 |
| 还款能力类 | 银行流水、收入证明、个税完税证明、社保参保证明、不动产权证书 |
| 信用历史类 | 贷款结清证明 |
| 业务申请类 | 贷款申请表、授权协议 |

### 4.6 材料项

```tsx
<button
  className={cn(
    "w-full h-11 pl-8 pr-3 py-2 flex items-center gap-2.5",
    "text-sm font-medium rounded-md my-0.5 transition-all duration-200",
    isActive
      ? "bg-blue-50 text-blue-800 font-semibold border-2 border-blue-500 border-l-4"
      : material.status === 'passed'
        ? "text-gray-500 hover:bg-gray-50"
        : "text-gray-700 hover:bg-gray-50"
  )}
>
  {statusIcon}
  <span>{materialName}</span>
</button>
```

#### 材料项状态样式

| 状态 | 图标 | 图标颜色 | 背景色 | 文字颜色 | 边框 |
|-----|------|---------|--------|---------|------|
| 选中(active) | - | - | `bg-blue-50` | `text-blue-800` | `border-2 border-blue-500 border-l-4` |
| 已通过(passed) | ✓ | `text-green-600` | 透明 | `text-gray-500` | 无 |
| 待审核(pending) | ○ | `text-gray-400` | 透明 | `text-gray-700` | 无 |
| 异常(warning) | ⚠ | `text-orange-500` | 透明 | `text-gray-700` | 无 |
| 不通过(failed) | ✗ | `text-red-600` | 透明 | `text-gray-700` | 无 |

#### 材料项规格

| 属性 | 值 | 说明 |
|-----|-----|------|
| 高度 | 44px | `h-11` |
| 左内边距 | 32px | `pl-8` (缩进) |
| 字体大小 | 14px | `text-sm` |
| 字重 | 500 (选中600) | `font-medium` / `font-semibold` |
| 间距 | 10px | `gap-2.5` |

---

## 5. 中栏 - 源文档预览 (DocumentPreviewContainer)

### 5.1 整体规格

```
┌────────────────────────────────────────┐
│  🔍+ 🔍- ⟳ ⛶                          │  ← 工具栏
├────────────────────────────────────────┤
│                                        │
│  ┌──────────────────────────────────┐  │
│  │         第1页 银行流水            │  │
│  │                                  │  │
│  │    [图片内容]                    │  │
│  │                                  │  │
│  └──────────────────────────────────┘  │
│                                        │
│  ┌──────────────────────────────────┐  │
│  │         第2页 银行流水 ⚠️         │  │  ← 错误页红色边框
│  │  ╔════════════════════════════╗  │  │
│  │  ║   图像完整性不通过           ║  │  │  ← 浮层提示
│  │  ║   反光区域                   ║  │  │
│  │  ╚════════════════════════════╝  │  │
│  └──────────────────────────────────┘  │
│                                        │
│  ┌──────────────────────────────────┐  │
│  │         第3页 银行流水 ⚠️         │  │
│  │  ...                             │  │
│  └──────────────────────────────────┘  │
│                                        │
│            [ 更新材料 ]                │  ← 校验失败时显示
└────────────────────────────────────────┘
```

### 5.2 容器样式

```tsx
<div className="flex-1 bg-gray-100 overflow-y-auto p-4 pb-[72px]">
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 宽度 | `flex-1` | 与右栏等宽 |
| 背景 | `bg-gray-100` | #F3F4F6 (浅灰) |
| 内边距 | 16px | `p-4` |
| 底部内边距 | 72px | `pb-[72px]` (为底部操作栏留空) |
| 溢出 | `overflow-y-auto` | 垂直滚动 |

### 5.3 工具栏

```tsx
<div className="flex items-center justify-between mb-4 bg-white rounded-lg px-4 py-2 shadow-sm">
  <div className="flex items-center gap-2">
    <button className="p-2 hover:bg-gray-100 rounded">🔍+</button>
    <button className="p-2 hover:bg-gray-100 rounded">🔍-</button>
    <button className="p-2 hover:bg-gray-100 rounded">⟳</button>
    <button className="p-2 hover:bg-gray-100 rounded">⛶</button>
  </div>
  <span className="text-sm text-gray-500">第 {current} / {total} 页</span>
</div>
```

#### 工具栏功能

| 图标 | 功能 | 快捷键 |
|-----|------|--------|
| 🔍+ | 放大 | `Ctrl + =` |
| 🔍- | 缩小 | `Ctrl + -` |
| ⟳ | 旋转 | `R` |
| ⛶ | 全屏 | `F` |

### 5.4 页面卡片

```tsx
<div className={cn(
  "bg-white rounded-lg shadow-sm overflow-hidden mb-4",
  isErrorPage && "ring-2 ring-red-500"
)}>
  {/* 页面标题 */}
  <div className="flex items-center justify-between px-4 py-2 bg-gray-50 border-b">
    <span className="text-sm font-medium text-gray-700">
      第{pageNumber}页 {materialName}
    </span>
    {isErrorPage && (
      <span className="text-xs text-red-600 flex items-center gap-1">
        ⚠️ 图像质量异常
      </span>
    )}
  </div>

  {/* 图片区域 */}
  <div className="relative">
    <img src={imageUrl} alt={`第${pageNumber}页`} className="w-full h-auto" />

    {/* 错误浮层 */}
    {isErrorPage && (
      <div className="absolute inset-0 bg-red-500/10 flex items-center justify-center">
        <div className="bg-white/95 rounded-lg px-6 py-4 shadow-lg text-center">
          <span className="text-red-600 font-medium">🔴 图像完整性不通过</span>
          <p className="text-sm text-gray-600 mt-1">存在反光区域</p>
        </div>
      </div>
    )}

    {/* 高亮坐标区域 */}
    {highlightCoords && (
      <div
        className="absolute border-2 border-blue-500 bg-blue-500/20"
        style={{
          left: highlightCoords.x,
          top: highlightCoords.y,
          width: highlightCoords.width,
          height: highlightCoords.height,
        }}
      />
    )}
  </div>
</div>
```

#### 页面卡片状态

| 状态 | 边框 | 浮层 |
|-----|------|------|
| 正常 | 无 | 无 |
| 错误页 | `ring-2 ring-red-500` | 红色半透明遮罩 + 提示框 |
| 字段高亮 | - | 蓝色边框 + 半透明背景 |

### 5.5 更新材料按钮

```tsx
{showUpdateButton && (
  <div className="sticky bottom-4 flex justify-center">
    <Button
      onClick={onUpdateMaterial}
      className="bg-orange-500 hover:bg-orange-600 text-white px-6 py-2 rounded-lg shadow-lg"
    >
      更新材料
    </Button>
  </div>
)}
```

**显示条件**：当前Tab为"完整性校验结论" 且 存在校验失败项

---

## 6. 右栏 - Tab内容区 (MaterialTabs)

### 6.1 整体规格

```
┌─────────────────────────────────────────┐
│  [录入解析结果]  [完整性校验结论]         │  ← Tab切换
├─────────────────────────────────────────┤
│                                         │
│     Tab内容区域                          │
│     (根据选中Tab显示不同内容)             │
│                                         │
└─────────────────────────────────────────┘
```

### 6.2 容器样式

```tsx
<div className="flex-1 bg-white border-l border-gray-200 flex flex-col overflow-y-auto pb-[72px]">
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 宽度 | `flex-1` | 与中栏等宽 |
| 背景 | `bg-white` | 白色 |
| 左边框 | `border-l border-gray-200` | 分隔线 |
| 底部内边距 | 72px | `pb-[72px]` |

### 6.3 Tab头部

```tsx
<div className="border-b border-gray-200 px-6 pt-4">
  <TabsList>
    <TabsTrigger value="parse-result">录入解析结果</TabsTrigger>
    <TabsTrigger value="validation-result">完整性校验结论</TabsTrigger>
  </TabsList>
</div>
```

#### Tab样式

| 状态 | 背景 | 文字颜色 | 边框 |
|-----|------|---------|------|
| 未选中 | 透明 | `text-gray-600` | 无 |
| 选中 | `bg-white` | `text-gray-900` | 底部 2px `border-primary` |
| Hover | `bg-gray-50` | `text-gray-700` | 无 |

---

## 7. Tab1: 录入解析结果 (OcrResultsPanel)

### 7.1 整体结构

```
┌─────────────────────────────────────────┐
│  录入解析结果                            │
├─────────────────────────────────────────┤
│  ═══════════ 第1页银行流水 ═══════════   │
│                                         │
│  ┌─ 文档信息 ─────────────────────────┐ │
│  │ 银行名称         示例银行A       │ │
│  │ 户名             客户甲              │ │
│  │ 账号             00000000****0000000  │ │
│  │ ...                                │ │
│  └─────────────────────────────────────┘ │
│                                         │
│  ┌─ 交易时间段 ───────────────────────┐ │
│  │ 2023-09-03 00:00:00 至             │ │
│  │ 2023-12-31 23:59:59                │ │
│  └─────────────────────────────────────┘ │
│                                         │
│  ┌─ 交易明细 ─────────────────────────┐ │
│  │ 收支│交易对方   │商品说明 │金额    │ │
│  │ 支出│示例金融..│示例支付B    │463.34  │ │
│  │ 收入│示例贸易..│工资代发│34223.0 │ │ ← 点击高亮
│  │ ...                                │ │
│  └─────────────────────────────────────┘ │
│                                         │
│  ═══════════ 第2页银行流水 ═══════════   │
│  ...                                    │
│                                         │
│            [✓ 确认解析结果]              │
└─────────────────────────────────────────┘
```

### 7.2 页面分隔标题

```tsx
<div className="flex items-center gap-4 my-6">
  <div className="flex-1 border-t-2 border-gray-200" />
  <span className="text-sm font-semibold text-gray-600 whitespace-nowrap">
    第{pageNumber}页 {materialName}
  </span>
  <div className="flex-1 border-t-2 border-gray-200" />
</div>
```

| 属性 | 值 |
|-----|-----|
| 分隔线 | 2px `border-gray-200` |
| 文字 | 14px, `font-semibold`, `text-gray-600` |
| 上下边距 | 24px (`my-6`) |

### 7.3 字段分组卡片

```tsx
<div className="bg-gray-50 rounded-lg p-4 mb-4">
  {/* 分组标题 */}
  <h4 className="text-sm font-semibold text-gray-700 mb-3 flex items-center gap-2">
    <span className="w-1 h-4 bg-primary rounded-full" />
    {groupName}
  </h4>

  {/* 字段列表 */}
  <div className="space-y-2">
    {fields.map(field => (
      <OcrField key={field.id} {...field} />
    ))}
  </div>
</div>
```

### 7.4 字段项 (OcrField)

```tsx
<div
  className={cn(
    "flex items-start py-2 px-3 rounded-md cursor-pointer transition-all",
    "hover:bg-blue-50",
    isHighlighted && "bg-blue-100 ring-1 ring-blue-300"
  )}
  onClick={() => onFieldClick(field)}
>
  <span className="w-28 text-sm text-gray-500 shrink-0">{fieldLabel}</span>
  <span className="text-sm text-gray-900 flex-1">{fieldValue}</span>
</div>
```

#### 字段项规格

| 属性 | 值 |
|-----|-----|
| 内边距 | 8px 12px (`py-2 px-3`) |
| 标签宽度 | 112px (`w-28`) |
| 标签颜色 | `text-gray-500` |
| 值颜色 | `text-gray-900` |
| Hover | `bg-blue-50` |
| 选中高亮 | `bg-blue-100 ring-1 ring-blue-300` |

### 7.5 交易明细表格

```tsx
<table className="w-full text-sm">
  <thead>
    <tr className="border-b border-gray-200">
      <th className="py-2 px-3 text-left font-medium text-gray-600">收支</th>
      <th className="py-2 px-3 text-left font-medium text-gray-600">交易对方</th>
      <th className="py-2 px-3 text-left font-medium text-gray-600">商品说明</th>
      <th className="py-2 px-3 text-right font-medium text-gray-600">金额</th>
    </tr>
  </thead>
  <tbody>
    {transactions.map(tx => (
      <tr
        key={tx.id}
        className="border-b border-gray-100 hover:bg-blue-50 cursor-pointer"
        onClick={() => onRowClick(tx)}
      >
        <td className={cn("py-2 px-3", tx.type === '收入' ? 'text-green-600' : 'text-red-600')}>
          {tx.type}
        </td>
        <td className="py-2 px-3 text-gray-700">{tx.counterparty}</td>
        <td className="py-2 px-3 text-gray-600">{tx.description}</td>
        <td className="py-2 px-3 text-right font-medium">{tx.amount}</td>
      </tr>
    ))}
  </tbody>
</table>
```

#### 交易类型颜色

| 类型 | 颜色 |
|-----|------|
| 收入 | `text-green-600` (#059669) |
| 支出 | `text-red-600` (#DC2626) |

### 7.6 确认解析结果按钮

```tsx
<div className="sticky bottom-0 bg-white border-t border-gray-200 p-4">
  <Button
    onClick={onConfirmParsing}
    disabled={!isScrolledToBottom}
    className="w-full bg-primary hover:bg-primary/90 text-white"
  >
    ✓ 确认解析结果
  </Button>
</div>
```

**启用条件**：内容超一屏时，需滚动到底部后启用

**点击行为**：
1. 标记解析结果已确认
2. 自动切换到"完整性校验结论"Tab

---

## 8. Tab2: 完整性校验结论 (ValidationPanel)

### 8.1 整体结构

```
┌─────────────────────────────────────────┐
│  完整性校验结论  │ 通过: 2  不通过: 1    │
├─────────────────────────────────────────┤
│                                         │
│  🔴 不通过 (1项)                         │
│  ┏━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━┓  │
│  ┃ ❌ 图像完整性              不通过  ┃  │
│  ┃ ─────────────────────────────────┃  │
│  ┃ 🤖 AI生成                         ┃  │
│  ┃                                   ┃  │
│  ┃ 问题描述:                         ┃  │
│  ┃ 图像存在明显反光和模糊问题...      ┃  │
│  ┃                                   ┃  │
│  ┃ 涉及区域: 第2页、第3页            ┃  │
│  ┃                                   ┃  │
│  ┃    [✓ 确认通过]   [↩ 打回补件]    ┃  │
│  ┗━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━┛  │
│                                         │
│  ✓ 通过 (2项)                           │
│  ┌─────────────────────────────────────┐│
│  │ ✅ 内容完整性               通过    ││
│  │ ...                                 ││
│  └─────────────────────────────────────┘│
│  ┌─────────────────────────────────────┐│
│  │ ✅ 周期完整性               通过    ││
│  │ ...                                 ││
│  └─────────────────────────────────────┘│
└─────────────────────────────────────────┘
```

### 8.2 统计摘要

```tsx
<div className="flex items-center justify-between mb-6">
  <h3 className="text-lg font-semibold text-gray-900">完整性校验结论</h3>
  <div className="flex items-center gap-4 text-sm">
    <span className="text-green-600">通过: {passedCount}</span>
    <span className="text-red-600">不通过: {failedCount}</span>
  </div>
</div>
```

### 8.3 校验项分组

#### 不通过分组

```tsx
{failedItems.length > 0 && (
  <div className="mb-6">
    <h4 className="text-sm font-semibold text-red-600 mb-3 flex items-center gap-2">
      🔴 不通过 ({failedItems.length}项)
    </h4>
    {failedItems.map(item => (
      <ValidationItem key={item.id} {...item} variant="failed" />
    ))}
  </div>
)}
```

#### 通过分组

```tsx
{passedItems.length > 0 && (
  <div>
    <h4 className="text-sm font-semibold text-green-600 mb-3 flex items-center gap-2">
      ✓ 通过 ({passedItems.length}项)
    </h4>
    {passedItems.map(item => (
      <ValidationItem key={item.id} {...item} variant="passed" />
    ))}
  </div>
)}
```

### 8.4 校验项卡片 (ValidationItem)

#### 不通过样式

```tsx
<div className="mb-4 border-2 border-red-300 bg-red-50 rounded-xl p-5">
  {/* 标题行 */}
  <div className="flex items-center justify-between mb-3">
    <span className="text-base font-semibold text-gray-900">{title}</span>
    <span className="text-sm font-medium text-red-600 flex items-center gap-1">
      ❌ 不通过
    </span>
  </div>

  <div className="border-t border-red-200 pt-3">
    {/* AI标签 */}
    <div className="flex items-center gap-2 mb-2">
      <Badge className="bg-blue-100 text-blue-700">🤖 AI生成</Badge>
    </div>

    {/* 问题描述 */}
    <div className="text-sm text-gray-700 leading-relaxed mb-3">
      {description}
    </div>

    {/* 涉及区域 */}
    {affectedPages && (
      <div className="text-sm text-gray-500 mb-4">
        涉及区域: {affectedPages.map(p => `第${p}页`).join('、')}
      </div>
    )}

    {/* 操作按钮 */}
    <div className="flex items-center gap-3">
      <Button variant="outline" size="sm">✓ 确认通过</Button>
      <Button variant="destructive" size="sm">↩ 打回补件</Button>
    </div>
  </div>
</div>
```

#### 不通过卡片规格

| 属性 | 值 |
|-----|-----|
| 边框 | 2px `border-red-300` |
| 背景 | `bg-red-50` |
| 圆角 | 12px (`rounded-xl`) |
| 内边距 | 20px (`p-5`) |
| 标题 | 16px, `font-semibold` |
| 状态图标 | ❌ `text-red-600` |

#### 通过样式

```tsx
<div className="mb-4 border border-gray-200 bg-white rounded-lg p-4">
  {/* 标题行 */}
  <div className="flex items-center justify-between mb-2">
    <span className="text-sm font-semibold text-gray-900">{title}</span>
    <span className="text-sm font-medium text-green-600 flex items-center gap-1">
      ✅ 通过
    </span>
  </div>

  {/* 描述 */}
  <div className="text-sm text-gray-600 leading-relaxed">
    {description}
  </div>
</div>
```

#### 通过卡片规格

| 属性 | 值 |
|-----|-----|
| 边框 | 1px `border-gray-200` |
| 背景 | `bg-white` |
| 圆角 | 8px (`rounded-lg`) |
| 内边距 | 16px (`p-4`) |
| 标题 | 14px, `font-semibold` |
| 状态图标 | ✅ `text-green-600` |

### 8.5 校验项排序规则

1. **不通过的项排在最前面** (红色 ❌)
2. 其次是通过的项 (绿色 ✅)

---

## 9. 底部操作栏 (ActionButtons)

### 9.1 整体规格

```
┌────────────────────────────────────────────────────────────────────────────┐
│  ○ 1.解析结果    ○ 2.校验结论                      [↩ 打回补件]  [✓ 审核确认] │
└────────────────────────────────────────────────────────────────────────────┘
```

### 9.2 容器样式

```tsx
<div className="fixed bottom-0 left-[240px] right-0 h-[72px]
                bg-white border-t-2 border-gray-200
                shadow-[0_-2px_8px_rgba(0,0,0,0.05)]
                px-8 flex items-center justify-between z-[46]">
```

| 属性 | 值 | 说明 |
|-----|-----|------|
| 定位 | `fixed bottom-0` | 固定在底部 |
| 左偏移 | `left-[240px]` | 不覆盖左栏 |
| 高度 | 72px | `h-[72px]` |
| 背景 | 白色 | `bg-white` |
| 上边框 | 2px `border-gray-200` | 分隔线 |
| 阴影 | 向上投影 | `shadow-[0_-2px_8px_rgba(0,0,0,0.05)]` |
| 层级 | z-46 | 在内容之上 |

### 9.3 步骤进度指示器

```tsx
<div className="flex items-center gap-4">
  <div className="flex items-center gap-2">
    <span className={cn(
      "text-xl leading-none",
      step1Completed ? "text-green-600" : "text-gray-400"
    )}>
      {step1Completed ? "✓" : "○"}
    </span>
    <span className={cn(
      "text-sm font-medium",
      step1Completed ? "text-green-600" : "text-gray-500"
    )}>
      1.解析结果
    </span>
  </div>

  <div className="flex items-center gap-2">
    <span className={cn(
      "text-xl leading-none",
      step2Completed ? "text-green-600" : "text-gray-400"
    )}>
      {step2Completed ? "✓" : "○"}
    </span>
    <span className={cn(
      "text-sm font-medium",
      step2Completed ? "text-green-600" : "text-gray-500"
    )}>
      2.校验结论
    </span>
  </div>
</div>
```

#### 步骤状态

| 状态 | 图标 | 图标颜色 | 文字颜色 |
|-----|------|---------|---------|
| 未完成 | ○ | `text-gray-400` | `text-gray-500` |
| 已完成 | ✓ | `text-green-600` | `text-green-600` |

### 9.4 操作按钮

#### 打回补件按钮

```tsx
<Button
  variant="outline"
  onClick={onReject}
  disabled={disabled || isLoading}
  className="h-10 px-6 text-sm font-semibold
             text-red-500 border-2 border-red-500 bg-white
             hover:bg-red-50 hover:border-red-600 hover:text-red-600
             rounded-lg
             disabled:opacity-50 disabled:bg-gray-50
             disabled:border-gray-200 disabled:text-gray-400
             transition-all"
>
  ↩ 打回补件
</Button>
```

| 状态 | 边框 | 文字 | 背景 |
|-----|------|------|------|
| 默认 | 2px `border-red-500` | `text-red-500` | 白色 |
| Hover | `border-red-600` | `text-red-600` | `bg-red-50` |
| 禁用 | `border-gray-200` | `text-gray-400` | `bg-gray-50` |

#### 审核确认按钮

```tsx
<Button
  onClick={onApprove}
  disabled={disabled || isLoading}
  className="h-10 px-6 text-sm font-semibold
             text-white bg-blue-500
             hover:bg-blue-600 hover:-translate-y-px
             rounded-lg
             shadow-[0_2px_4px_rgba(59,130,246,0.2)]
             hover:shadow-[0_4px_8px_rgba(59,130,246,0.3)]
             disabled:opacity-60 disabled:bg-gray-400
             disabled:shadow-none disabled:translate-y-0
             transition-all"
>
  {isLoading && <Loader2 className="mr-2 h-4 w-4 animate-spin" />}
  ✓ 审核确认
</Button>
```

| 状态 | 背景 | 阴影 | 位移 |
|-----|------|------|------|
| 默认 | `bg-blue-500` | 浅阴影 | 0 |
| Hover | `bg-blue-600` | 深阴影 | `-translate-y-px` |
| 禁用 | `bg-gray-400` | 无 | 0 |
| 加载中 | `bg-blue-500` | 浅阴影 | 0 + 旋转图标 |

---

## 10. 弹窗设计

### 10.1 打回补件弹窗 (RejectDialog)

```
┌─────────────────────────────────────────────────┐
│  打回补件                                    ✕  │
├─────────────────────────────────────────────────┤
│                                                 │
│  打回材料                                       │
│  银行流水                                       │
│                                                 │
│  打回原因                        [🤖 AI生成]    │
│  ┌─────────────────────────────────────────┐   │
│  │ 【图像质量问题】                         │   │
│  │ 银行流水第2页、第3页出现反光...          │   │
│  │                                          │   │
│  │ 补件要求：                               │   │
│  │ - 重新拍摄或扫描                         │   │
│  │ - 无遮挡物                               │   │
│  │ - 无反光                                 │   │
│  │ - 图像清晰可辨                           │   │
│  └─────────────────────────────────────────┘   │
│                                                 │
│  ┌─────────────────────────────────────────┐   │
│  │ 确认后将发送通知给客户经理（MJU），      │   │
│  │ 要求重新上传该材料。                     │   │
│  └─────────────────────────────────────────┘   │
│                                                 │
├─────────────────────────────────────────────────┤
│                       [取消]    [确认打回]      │
└─────────────────────────────────────────────────┘
```

#### 弹窗规格

| 属性 | 值 |
|-----|-----|
| 最大宽度 | 672px (`max-w-2xl`) |
| 标题 | 20px (`text-xl`) |
| 文本域高度 | 最小 200px |
| 提示框背景 | `bg-gray-50` |

### 10.2 审核完成弹窗 (CompleteDialog)

```
┌─────────────────────────────────────────────────┐
│                                                 │
│            🎉 材料录入审核完成                   │
│                                                 │
├─────────────────────────────────────────────────┤
│                                                 │
│  申请人:          客户甲 (CR0000000002)           │
│  审核材料:        8项                           │
│  审核结果:        全部通过                       │
│                                                 │
│  ┌─────────────────────────────────────────┐   │
│  │ 该申请将流转至"信贷业务审批"阶段          │   │
│  └─────────────────────────────────────────┘   │
│                                                 │
├─────────────────────────────────────────────────┤
│               [返回工作台]                       │
└─────────────────────────────────────────────────┘
```

#### 弹窗规格

| 属性 | 值 |
|-----|-----|
| 最大宽度 | 448px (`max-w-md`) |
| 标题 | 24px (`text-2xl`), 居中 |
| 信息框背景 | `bg-blue-50` |
| 按钮 | `w-full` |

---

## 11. 交互规范

### 11.1 点击字段高亮定位

```typescript
// 点击右侧解析字段
const handleFieldClick = (field: OcrField) => {
  // 1. 高亮该字段（右侧）
  setHighlightedFieldId(field.id)

  // 2. 获取字段在源文档中的坐标
  const coords = field.coordinates

  // 3. 滚动中栏到对应页面
  scrollToPage(field.pageNumber)

  // 4. 在图片上绘制高亮框
  setHighlightCoords({
    pageNumber: field.pageNumber,
    x: coords.x,
    y: coords.y,
    width: coords.width,
    height: coords.height,
  })

  // 5. 3秒后自动清除高亮
  setTimeout(() => {
    setHighlightedFieldId(null)
    setHighlightCoords(null)
  }, 3000)
}
```

### 11.2 Tab切换联动

| 切换到 | 中栏行为 |
|-------|---------|
| 录入解析结果 | 滚动到第1页顶部，清除错误高亮 |
| 完整性校验结论 | 自动滚动到第一个错误页（如第2页），显示错误高亮 |

### 11.3 审核流程

```
1. 进入页面
   └→ 自动选中第一个"待审核"材料
   └→ 默认显示"录入解析结果"Tab

2. 确认解析结果
   └→ 滚动到底部后启用按钮
   └→ 点击后切换到"完整性校验结论"Tab
   └→ 步骤1标记为 ✓

3. 审核校验结论
   └→ 查看校验结果
   └→ 不通过项可单独"确认通过"或"打回补件"

4. 最终操作
   └→ 打回补件: 弹窗确认 → 发通知 → 返回首页
   └→ 审核确认: 更新状态 → 弹窗提示 → 返回首页
```

---

## 12. 响应式设计

### 12.1 最小支持宽度

本页面为复杂操作界面，最小支持宽度为 **1280px**。

### 12.2 宽屏优化

```css
/* 超过1920px时，限制最大宽度 */
@media (min-width: 1920px) {
  .page-container {
    max-width: 1920px;
    margin: 0 auto;
  }
}
```

---

## 13. 无障碍性

### 13.1 键盘导航

| 快捷键 | 功能 |
|-------|------|
| `Tab` | 在交互元素间切换 |
| `Enter` | 确认当前操作 |
| `Escape` | 关闭弹窗 |
| `↑` / `↓` | 在材料列表中导航 |
| `←` / `→` | 在Tab间切换 |

### 13.2 ARIA标签

```tsx
{/* 材料导航 */}
<nav aria-label="材料导航">
  <h2 id="nav-title">材料录入审核</h2>
  <ul role="tree" aria-labelledby="nav-title">
    <li role="treeitem" aria-expanded="true">
      基础身份类
      <ul role="group">
        <li role="treeitem" aria-selected="true">身份证</li>
      </ul>
    </li>
  </ul>
</nav>

{/* Tab区域 */}
<div role="tablist" aria-label="审核内容">
  <button role="tab" aria-selected="true" aria-controls="panel-1">
    录入解析结果
  </button>
  <button role="tab" aria-selected="false" aria-controls="panel-2">
    完整性校验结论
  </button>
</div>
```

---

## 14. 性能优化

### 14.1 图片懒加载

```tsx
<img
  src={imageUrl}
  alt={`第${pageNumber}页`}
  loading="lazy"
  decoding="async"
/>
```

### 14.2 虚拟滚动（大量交易记录）

```tsx
// 当交易记录超过100条时，使用虚拟滚动
import { FixedSizeList } from 'react-window'

{transactions.length > 100 ? (
  <FixedSizeList
    height={400}
    itemCount={transactions.length}
    itemSize={44}
    width="100%"
  >
    {TransactionRow}
  </FixedSizeList>
) : (
  <table>...</table>
)}
```

### 14.3 状态缓存

```typescript
// 使用 useMemo 缓存过滤后的材料列表
const materialsByCategory = useMemo(() => {
  return materials.reduce((acc, material) => {
    if (!acc[material.category]) {
      acc[material.category] = []
    }
    acc[material.category].push(material)
    return acc
  }, {} as Record<MaterialCategory, Material[]>)
}, [materials])
```

---

## 15. 测试检查清单

### 15.1 视觉测试

- [ ] 三栏布局比例正确（240px : flex-1 : flex-1）
- [ ] 面包屑导航显示完整
- [ ] 材料状态图标颜色正确
- [ ] 选中材料有蓝色高亮边框
- [ ] 错误页有红色边框和浮层
- [ ] Tab切换样式正确

### 15.2 交互测试

- [ ] 点击材料项切换内容
- [ ] 点击字段高亮源文档对应位置
- [ ] 确认解析结果后切换Tab
- [ ] 打回补件弹窗正常显示
- [ ] 审核确认后弹窗提示

### 15.3 数据测试

- [ ] OCR解析结果按页分组显示
- [ ] 校验结论按通过/不通过分组
- [ ] 进度条正确计算

### 15.4 无障碍测试

- [ ] 键盘可完整导航
- [ ] 屏幕阅读器正确朗读
- [ ] 焦点状态可见

---

## 16. 组件文件结构

```
components/material-review/
├── application-header.tsx        # 面包屑导航栏
├── material-sidebar.tsx          # 左栏-材料导航
├── document-preview-container.tsx # 中栏-容器
├── document-preview.tsx          # 中栏-文档预览
├── page-image.tsx               # 页面图片组件
├── coordinate-highlight.tsx     # 坐标高亮组件
├── preview-toolbar.tsx          # 预览工具栏
├── material-tabs.tsx            # 右栏-Tab容器
├── ocr-results-panel-new.tsx    # Tab1-解析结果
├── ocr-field-group.tsx          # 字段分组
├── ocr-field.tsx                # 单个字段
├── transaction-table.tsx        # 交易明细表格
├── validation-panel.tsx         # Tab2-校验结论
├── validation-summary.tsx       # 校验摘要
├── validation-item.tsx          # 校验项卡片
├── action-buttons.tsx           # 底部操作栏
├── rejection-dialog.tsx         # 打回弹窗
└── index.ts                     # 导出
```

---

**文档版本**: 1.0
**最后更新**: 2026-01-28
**负责人**: UI/UX 设计团队
