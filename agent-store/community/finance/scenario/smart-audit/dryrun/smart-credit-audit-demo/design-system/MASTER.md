# 智能信贷审核系统 - 设计系统 Master

> **版本**: 1.0
> **更新日期**: 2026-01-27
> **适用范围**: 全局设计规范（所有页面的默认标准）

---

## 🎨 设计理念

**行业定位**: 金融科技 (FinTech) - 信贷审核
**设计风格**: 专业 • 可信赖 • 数据驱动 • 高效
**目标用户**: 信贷专员、审批专家、业务专家

**核心原则**:
1. **专业性优先** - 使用克制的色彩和清晰的层次
2. **信息密度平衡** - 数据丰富但不拥挤
3. **状态可视化** - 通过颜色快速识别审核状态
4. **操作可追溯** - 所有关键操作有明确视觉反馈

---

## 🎨 配色方案

### 主色调 (Primary)

**深蓝色系 - 代表信任与专业**

```css
/* Light Mode */
--primary-50:  #EFF6FF;   /* 背景高亮 */
--primary-100: #DBEAFE;   /* Hover 背景 */
--primary-200: #BFDBFE;   /* 辅助元素 */
--primary-500: #3B82F6;   /* 主按钮、链接 */
--primary-600: #2563EB;   /* Hover 状态 */
--primary-700: #1D4ED8;   /* Active 状态 */
--primary-900: #1E3A8A;   /* 深色文本 */

/* Dark Mode */
--primary-dark-400: #60A5FA;  /* 主按钮 */
--primary-dark-500: #3B82F6;  /* Hover */
--primary-dark-600: #2563EB;  /* Active */
```

### 语义色彩 (Semantic Colors)

#### 成功 (Success) - 审批通过 / 材料合规
```css
--success-50:  #ECFDF5;   /* 背景 */
--success-500: #10B981;   /* 主色 */
--success-600: #059669;   /* Hover */
--success-700: #047857;   /* Active */
```

#### 警告 (Warning) - 待处理 / 需要注意
```css
--warning-50:  #FFFBEB;   /* 背景 */
--warning-500: #F59E0B;   /* 主色 */
--warning-600: #D97706;   /* Hover */
--warning-700: #B45309;   /* Active */
```

#### 危险 (Danger) - 拒绝 / 错误 / 不合规
```css
--danger-50:  #FEF2F2;    /* 背景 */
--danger-500: #EF4444;    /* 主色 */
--danger-600: #DC2626;    /* Hover */
--danger-700: #B91C1C;    /* Active */
```

#### 信息 (Info) - 中性提示
```css
--info-50:  #F0F9FF;      /* 背景 */
--info-500: #0EA5E9;      /* 主色 */
--info-600: #0284C7;      /* Hover */
```

### 中性色 (Neutral) - Slate 系列

**专业灰色调，适合金融界面**

```css
/* Light Mode */
--gray-50:  #F8FAFC;      /* 页面背景 */
--gray-100: #F1F5F9;      /* 卡片背景 */
--gray-200: #E2E8F0;      /* 分隔线 */
--gray-300: #CBD5E1;      /* 禁用状态 */
--gray-400: #94A3B8;      /* 次要文本 */
--gray-500: #64748B;      /* 占位符 */
--gray-600: #475569;      /* 正文文本 */
--gray-700: #334155;      /* 副标题 */
--gray-800: #1E293B;      /* 标题 */
--gray-900: #0F172A;      /* 主标题 */

/* Dark Mode */
--gray-dark-50:  #1E293B;  /* 卡片背景 */
--gray-dark-100: #334155;  /* Hover 背景 */
--gray-dark-700: #CBD5E1;  /* 正文文本 */
--gray-dark-800: #E2E8F0;  /* 副标题 */
--gray-dark-900: #F1F5F9;  /* 主标题 */
```

---

## 📐 间距系统 (Spacing Scale)

遵循 **8px 基准网格**，确保视觉一致性：

```css
--spacing-1:  0.25rem;  /*  4px - 超小间距 */
--spacing-2:  0.5rem;   /*  8px - 元素内边距 */
--spacing-3:  0.75rem;  /* 12px - 紧凑间距 */
--spacing-4:  1rem;     /* 16px - 标准间距 */
--spacing-6:  1.5rem;   /* 24px - 组件间距 */
--spacing-8:  2rem;     /* 32px - 区块间距 */
--spacing-12: 3rem;     /* 48px - 大区块间距 */
--spacing-16: 4rem;     /* 64px - 页面级间距 */
```

**常用场景**:
- 卡片内边距: `p-6` (24px)
- 按钮内边距: `px-4 py-2` (16px × 8px)
- 表单字段间距: `space-y-4` (16px)
- 页面容器: `px-4 py-8` (16px × 32px)

---

## 🔤 字体系统 (Typography)

### 字体家族

**主字体**: **Inter** (Google Fonts)
- 优点: 现代、专业、高可读性、数字友好
- 用途: 标题 + 正文统一使用

**备选字体栈**:
```css
font-family: 'Inter', -apple-system, BlinkMacSystemFont, 'Segoe UI',
             'Microsoft YaHei', sans-serif;
```

### 字体尺寸与层级

| 用途 | Class | 尺寸 | 行高 | 字重 |
|------|-------|------|------|------|
| **H1 - 页面主标题** | `text-3xl` | 30px | 1.2 | 600 (Semibold) |
| **H2 - 区块标题** | `text-2xl` | 24px | 1.3 | 600 (Semibold) |
| **H3 - 子区块标题** | `text-xl` | 20px | 1.4 | 600 (Semibold) |
| **H4 - 卡片标题** | `text-lg` | 18px | 1.5 | 600 (Semibold) |
| **正文 (Body)** | `text-base` | 16px | 1.6 | 400 (Regular) |
| **小文本 (Small)** | `text-sm` | 14px | 1.5 | 400 (Regular) |
| **辅助文本 (Caption)** | `text-xs` | 12px | 1.4 | 400 (Regular) |

### 文本颜色层级

```css
/* Light Mode */
.text-primary    → text-gray-900  /* 主标题 */
.text-secondary  → text-gray-700  /* 副标题 */
.text-body       → text-gray-600  /* 正文 */
.text-muted      → text-gray-500  /* 次要信息 */
.text-disabled   → text-gray-400  /* 禁用状态 */

/* Dark Mode */
.dark .text-primary    → text-gray-100
.dark .text-secondary  → text-gray-300
.dark .text-body       → text-gray-400
.dark .text-muted      → text-gray-500
```

---

## 🎯 组件设计规范

### 按钮 (Buttons)

#### 主按钮 (Primary)
```tsx
<Button className="bg-primary-600 hover:bg-primary-700 text-white
                   px-4 py-2 rounded-lg font-medium
                   transition-colors duration-200">
  提交审核
</Button>
```

#### 次要按钮 (Secondary)
```tsx
<Button variant="outline" className="border-gray-300 text-gray-700
                                      hover:bg-gray-50">
  取消
</Button>
```

#### 危险按钮 (Danger)
```tsx
<Button className="bg-danger-600 hover:bg-danger-700 text-white">
  驳回申请
</Button>
```

**尺寸规范**:
- 小按钮: `px-3 py-1.5 text-sm` (高度 32px)
- 标准按钮: `px-4 py-2 text-base` (高度 40px)
- 大按钮: `px-6 py-3 text-lg` (高度 48px)

---

### 卡片 (Cards)

#### 标准卡片
```tsx
<Card className="bg-white border border-gray-200 rounded-lg shadow-sm
                 hover:shadow-md transition-shadow p-6">
  <CardHeader>
    <CardTitle className="text-xl font-semibold text-gray-900">
      标题
    </CardTitle>
  </CardHeader>
  <CardContent>
    内容
  </CardContent>
</Card>
```

**视觉层级**:
- 一级卡片 (主要内容): `shadow-sm hover:shadow-md`
- 二级卡片 (嵌套内容): `border border-gray-200`
- 三级卡片 (辅助信息): `bg-gray-50 border-0`

---

### 表格 (Tables)

**关键样式**:
```tsx
<Table>
  <TableHeader className="bg-gray-50 border-b border-gray-200">
    <TableRow>
      <TableHead className="text-gray-700 font-semibold">列名</TableHead>
    </TableRow>
  </TableHeader>
  <TableBody>
    <TableRow className="hover:bg-gray-50 border-b border-gray-100">
      <TableCell className="text-gray-600">数据</TableCell>
    </TableRow>
  </TableBody>
</Table>
```

**状态徽章** (用于表格中的审核状态):
```tsx
{/* 待审核 */}
<Badge className="bg-warning-100 text-warning-700 border-warning-200">
  待审核
</Badge>

{/* 审核通过 */}
<Badge className="bg-success-100 text-success-700 border-success-200">
  已通过
</Badge>

{/* 已驳回 */}
<Badge className="bg-danger-100 text-danger-700 border-danger-200">
  已驳回
</Badge>
```

---

### 表单 (Forms)

#### 输入框
```tsx
<Input
  className="border-gray-300 focus:border-primary-500 focus:ring-primary-500
             text-gray-900 placeholder:text-gray-400"
  placeholder="请输入申请编号"
/>
```

#### 错误状态
```tsx
<Input
  className="border-danger-500 focus:border-danger-500 focus:ring-danger-500"
/>
<p className="text-sm text-danger-600 mt-1">错误提示信息</p>
```

---

## 🎭 状态可视化

### 审核状态色彩映射

| 状态 | 背景色 | 文字色 | 边框色 | 语义 |
|------|--------|--------|--------|------|
| **待提交** | `bg-gray-100` | `text-gray-700` | `border-gray-300` | 初始状态 |
| **待审核** | `bg-warning-50` | `text-warning-700` | `border-warning-200` | 进行中 |
| **审核中** | `bg-info-50` | `text-info-700` | `border-info-200` | 处理中 |
| **已通过** | `bg-success-50` | `text-success-700` | `border-success-200` | 成功 |
| **已驳回** | `bg-danger-50` | `text-danger-700` | `border-danger-200` | 失败 |
| **补件中** | `bg-warning-50` | `text-warning-700` | `border-warning-200` | 需要操作 |

---

## 🌓 深色模式适配

### 自动切换规则

**背景色转换**:
```css
/* Light → Dark */
bg-white        → bg-gray-900
bg-gray-50      → bg-gray-800
bg-gray-100     → bg-gray-700
```

**文本色转换**:
```css
text-gray-900   → text-gray-100
text-gray-700   → text-gray-300
text-gray-600   → text-gray-400
```

**边框色转换**:
```css
border-gray-200 → border-gray-700
border-gray-300 → border-gray-600
```

**实现方式**:
```tsx
// 使用 Tailwind 的 dark: 前缀
<div className="bg-white dark:bg-gray-900
                text-gray-900 dark:text-gray-100">
```

---

## 🔍 无障碍性 (Accessibility)

### 色彩对比度要求

遵循 **WCAG 2.1 AA 标准**:
- 正文文本: 最小 **4.5:1** 对比度
- 大文本 (18px+): 最小 **3:1** 对比度
- 交互元素: 最小 **3:1** 对比度

### 键盘导航

**Focus 状态样式**:
```css
focus:outline-none
focus:ring-2
focus:ring-primary-500
focus:ring-offset-2
```

**Tab 顺序规则**:
1. 表单字段按视觉顺序排列
2. 模态框内部循环 Tab
3. 跳过隐藏元素

---

## 📱 响应式设计

### 断点系统

```css
/* Tailwind 默认断点 */
sm:  640px   /* 手机横屏 / 小平板 */
md:  768px   /* 平板 */
lg:  1024px  /* 小笔记本 */
xl:  1280px  /* 台式机 */
2xl: 1536px  /* 大屏 */
```

### 布局适配策略

| 屏幕尺寸 | 导航栏 | 侧边栏 | 表格 | 卡片网格 |
|----------|--------|--------|------|----------|
| **手机 (<640px)** | 汉堡菜单 | 抽屉 | 横向滚动 | 1 列 |
| **平板 (640-1024px)** | 顶部栏 | 抽屉 | 响应式列 | 2 列 |
| **桌面 (>1024px)** | 顶部栏 | 固定侧栏 | 完整表格 | 3-4 列 |

---

## ⚡ 性能优化

### 动画时长

```css
/* 微交互 */
transition-all duration-150  /* Hover 状态 */
transition-all duration-200  /* 按钮点击 */

/* 页面过渡 */
transition-all duration-300  /* 面板展开/收起 */
transition-all duration-500  /* 页面切换 */
```

**禁用动画 (尊重用户偏好)**:
```css
@media (prefers-reduced-motion: reduce) {
  * {
    animation-duration: 0.01ms !important;
    transition-duration: 0.01ms !important;
  }
}
```

---

## 🚫 反模式 (Anti-patterns)

**禁止使用**:

❌ **Emoji 作为图标**
```tsx
// 错误
<button>🎨 设计</button>

// 正确
<button><PaintBrushIcon className="w-4 h-4" /> 设计</button>
```

❌ **低对比度文本**
```css
/* 错误 - Light Mode 使用浅灰色正文 */
color: #CBD5E1; /* gray-300 */

/* 正确 */
color: #475569; /* gray-600 */
```

❌ **过度使用颜色**
- 一个页面主色调不超过 3 种
- 语义色彩仅用于对应状态

❌ **不一致的圆角**
- 统一使用 `rounded-lg` (8px)
- 小元素可用 `rounded-md` (6px)
- 避免混用不同圆角值

---

## 📦 快速参考

### 常用组合类

```tsx
// 页面容器
<div className="max-w-7xl mx-auto px-4 sm:px-6 lg:px-8 py-8">

// 卡片容器
<div className="bg-white rounded-lg shadow-sm border border-gray-200 p-6">

// 分隔线
<hr className="border-gray-200 my-6" />

// Hover 可点击卡片
<div className="cursor-pointer transition-all hover:shadow-md hover:border-primary-500">

// 状态徽章
<span className="px-2 py-1 text-xs font-medium rounded-full
                 bg-success-100 text-success-700">
  已通过
</span>
```

---

## 🔄 更新日志

| 版本 | 日期 | 更新内容 |
|------|------|----------|
| 1.0 | 2026-01-27 | 初始版本 - 完整设计系统建立 |

---

**注意**: 页面级覆盖规则请查看 `design-system/pages/<page-name>.md`
