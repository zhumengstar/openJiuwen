# UI 设计系统 - 可复用规范

> 从智能信贷审核演示系统中提炼的完整 UI 设计规范，可直接用于下一个项目。

---

## 📋 目录

- [技术栈](#技术栈)
- [设计原则](#设计原则)
- [颜色系统](#颜色系统)
- [排版系统](#排版系统)
- [组件库](#组件库)
- [布局模式](#布局模式)
- [工具类](#工具类)
- [快速复用指南](#快速复用指南)

---

## 🛠 技术栈

| 技术 | 版本 | 用途 |
|------|------|------|
| **Next.js** | 14+ | React 框架（App Router） |
| **TypeScript** | 5+ | 类型安全 |
| **Tailwind CSS** | v4 | 样式系统 |
| **Radix UI** | latest | 无障碍组件基础 |
| **Lucide React** | latest | 图标库 |
| **clsx + tailwind-merge** | latest | 类名合并 |

---

## 🎨 设计原则

### 1. 一致性
- 统一的颜色系统和间距规范
- 所有组件遵循相同的设计模式
- 统一的交互反馈（悬停、焦点、禁用状态）

### 2. 可访问性
- 支持键盘导航
- 屏幕阅读器友好（ARIA 属性）
- 焦点可见性（focus-visible 环）
- 足够的颜色对比度（WCAG AA 标准）

### 3. 响应式
- 移动优先设计
- 断点：`sm:`, `md:`, `lg:`, `xl:`
- 流式布局 + 网格系统

### 4. 可扩展性
- 基于 CSS 变量的主题系统
- 组件化设计，易于组合
- 支持暗色模式（预定义变量）

---

## 🌈 颜色系统

### 色彩格式说明

所有颜色使用 **HSL 格式**的 CSS 变量定义：
```css
--color-name: H S L%;  /* 色相 饱和度 亮度 */
/* 使用方式 */
color: hsl(var(--color-name));
```

### 基础色彩

```css
/* 背景与文字 */
--background: 0 0% 100%;          /* 纯白背景 */
--foreground: 222 47% 11%;        /* 深灰文字 */

/* 卡片 */
--card: 0 0% 100%;
--card-foreground: 222 47% 11%;
--card-hover: 210 20% 96%;        /* 卡片悬停 */

/* 弹窗/浮层 */
--popover: 0 0% 100%;
--popover-foreground: 222 47% 11%;
```

### 主色调 - 专业蓝

```css
/* 完整色阶 */
--color-primary-50: 217 91% 95%;   /* 背景高亮 */
--color-primary-100: 217 91% 90%;  /* Hover 背景 */
--color-primary-200: 217 91% 80%;  /* 辅助元素 */
--color-primary-500: 217 91% 60%;  /* 主按钮、链接 */
--color-primary-600: 217 91% 55%;  /* Hover 状态 */
--color-primary-700: 217 91% 50%;  /* Active 状态 */
--color-primary-900: 217 91% 25%;  /* 深色文本 */

/* 向后兼容变量 */
--primary: var(--color-primary-500);
--primary-hover: var(--color-primary-600);
--primary-active: var(--color-primary-700);
```

### 次要色彩

```css
--secondary: 215 20% 85%;              /* 浅蓝灰背景 */
--secondary-foreground: 222 47% 11%;   /* 次要背景文字 */
--muted: 214 32% 91%;                  /* 浅灰背景 */
--muted-foreground: 215 16% 47%;       /* 灰色文字 */
```

### 边框与分隔线

```css
--border: 214 32% 91%;          /* 浅灰边框 */
--border-strong: 214 32% 80%;   /* 深灰边框（强调） */
--input: 214 32% 91%;           /* 输入框边框 */
--ring: 217 91% 60%;            /* 焦点环 */
```

### 状态色彩

| 状态 | 变量 | 用途 |
|------|------|------|
| **成功** | `--success: 160 84% 39%` | 审核通过 |
| **警告** | `--warning: 38 92% 50%` | 需要关注 |
| **危险** | `--destructive: 0 84% 60%` | 审核拒绝、删除 |
| **待审核** | `--pending: 215 25% 65%` | 等待中 |
| **审核中** | `--processing: 217 91% 55%` | 处理中 |
| **已打回** | `--rejected: 15 85% 55%` | 需要修改 |
| **已完成** | `--completed: 160 70% 45%` | 流程结束 |
| **信息** | `--info: 195 85% 50%` | 补充说明 |

每个状态都有对应的 `*-hover` 和 `*-light` 变量。

### 阴影

```css
--shadow-sm: 0 1px 2px 0 rgb(0 0 0 / 0.05);
--shadow: 0 1px 3px 0 rgb(0 0 0 / 0.1), 0 1px 2px -1px rgb(0 0 0 / 0.1);
--shadow-md: 0 4px 6px -1px rgb(0 0 0 / 0.1), 0 2px 4px -2px rgb(0 0 0 / 0.1);
--shadow-lg: 0 10px 15px -3px rgb(0 0 0 / 0.1), 0 4px 6px -4px rgb(0 0 0 / 0.1);
```

### 圆角

```css
--radius: 0.5rem;      /* 8px - 默认 */
--radius-sm: 0.375rem; /* 6px - 小元素 */
--radius-md: 0.75rem;  /* 12px - 卡片 */
--radius-lg: 1rem;     /* 16px - 对话框 */
```

### 暗色模式支持（可选）

```css
.dark {
  --background: 222 47% 11%;
  --foreground: 210 20% 98%;
  --card: 222 47% 15%;
  --card-foreground: 210 20% 98%;
  --primary: 217 91% 60%;
  --muted: 217 33% 17%;
  --muted-foreground: 215 20% 65%;
  --border: 217 33% 17%;
}
```

---

## ✍️ 排版系统

### 字体家族

```css
font-family: system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto,
             "Helvetica Neue", Arial, "Noto Sans", sans-serif,
             "Apple Color Emoji", "Segoe UI Emoji", "Segoe UI Symbol",
             "Noto Color Emoji";
```

### 标题层级

| 元素 | 大小 | 字重 | 字间距 |
|------|------|------|--------|
| `h1` | 1.875rem (30px) | 700 | -0.025em |
| `h2` | 1.5rem (24px) | 600 | -0.025em |
| `h3` | 1.25rem (20px) | 600 | -0.025em |
| `h4` | 1.125rem (18px) | 500 | normal |
| `h5, h6` | 1rem (16px) | 500 | normal |

### 代码字体

```css
font-family: ui-monospace, SFMono-Regular, "SF Mono", Menlo, Consolas,
             "Liberation Mono", monospace;
font-size: 0.875rem (14px);
```

---

## 📦 组件库

### 基础组件清单（22个）

| 组件 | 文件 | 用途 |
|------|------|------|
| Button | `button.tsx` | 按钮 |
| Card | `card.tsx` | 卡片容器 |
| Input | `input.tsx` | 输入框 |
| Textarea | `textarea.tsx` | 多行输入 |
| Select | `select.tsx` | 下拉选择 |
| Checkbox | `checkbox.tsx` | 复选框 |
| Radio Group | `radio-group.tsx` | 单选组 |
| Label | `label.tsx` | 表单标签 |
| Badge | `badge.tsx` | 徽章 |
| Avatar | `avatar.tsx` | 头像 |
| Dialog | `dialog.tsx` | 对话框 |
| Sheet | `sheet.tsx` | 侧边抽屉 |
| Dropdown Menu | `dropdown-menu.tsx` | 下拉菜单 |
| Tabs | `tabs.tsx` | 标签页 |
| Table | `table.tsx` | 表格 |
| Scroll Area | `scroll-area.tsx` | 滚动区域 |
| Separator | `separator.tsx` | 分隔线 |
| Collapsible | `collapsible.tsx` | 折叠面板 |
| Toast | `toast.tsx` | 消息提示 |
| Toaster | `toaster.tsx` | Toast 容器 |
| Alert | `alert.tsx` | 警告提示 |

### Button 组件

```tsx
// variants: default | outline | link | destructive | secondary | ghost
// sizes: default | sm | lg | icon

<Button variant="default">默认按钮</Button>
<Button variant="outline">轮廓按钮</Button>
<Button variant="link">链接按钮</Button>
<Button variant="destructive">危险按钮</Button>
<Button variant="secondary">次要按钮</Button>
<Button variant="ghost">幽灵按钮</Button>

<Button size="sm">小按钮</Button>
<Button size="default">默认按钮</Button>
<Button size="lg">大按钮</Button>
<Button size="icon"><Icon /></Button>
```

**样式实现：**
```tsx
const baseStyles = "inline-flex items-center justify-center rounded-md font-medium transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-blue-500 disabled:pointer-events-none disabled:opacity-50"

const variantStyles = {
  default: "bg-blue-600 text-white hover:bg-blue-700",
  outline: "border border-gray-300 bg-white hover:bg-gray-50",
  link: "text-blue-600 underline-offset-4 hover:underline",
  destructive: "bg-red-600 text-white hover:bg-red-700",
  secondary: "bg-gray-200 text-gray-900 hover:bg-gray-300",
  ghost: "hover:bg-gray-100 hover:text-gray-900"
}

const sizeStyles = {
  default: "h-10 px-4 py-2",
  sm: "h-8 px-3 text-sm",
  lg: "h-12 px-8",
  icon: "h-10 w-10"
}
```

### Card 组件

```tsx
<Card>
  <CardHeader>
    <CardTitle>卡片标题</CardTitle>
    <CardDescription>卡片描述</CardDescription>
  </CardHeader>
  <CardContent>
    卡片内容
  </CardContent>
  <CardFooter>
    <Button>操作</Button>
  </CardFooter>
</Card>
```

**样式实现：**
```tsx
<div className="rounded-lg border bg-card text-card-foreground shadow-sm">
```

### Badge 组件

```tsx
// 使用工具类（已在 globals.css 中定义）

<span className="badge badge-success">成功</span>
<span className="badge badge-warning">警告</span>
<span className="badge badge-destructive">危险</span>
<span className="badge badge-pending">待审核</span>
<span className="badge badge-processing">审核中</span>
<span className="badge badge-rejected">已打回</span>
<span className="badge badge-completed">已完成</span>
<span className="badge badge-info">信息</span>
```

---

## 📐 布局模式

### 响应式断点

```css
/* Tailwind 默认断点 */
sm: 640px   /* 手机横屏 */
md: 768px   /* 平板 */
lg: 1024px  /* 桌面 */
xl: 1280px  /* 大屏 */
```

### 页面布局

```tsx
// 标准布局
<div className="min-h-screen bg-background">
  <header className="border-b">...</header>
  <main className="p-6">...</main>
  <footer className="border-t">...</footer>
</div>

// 全宽布局（特定页面如材料审核）
<div className="min-h-screen bg-background">
  <main className="h-full">...</main>
</div>
```

### 卡片网格

```tsx
// 响应式网格
<div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
  <Card>...</Card>
  <Card>...</Card>
  <Card>...</Card>
</div>
```

### 双栏布局

```tsx
// 左侧导航 + 右侧内容
<div className="flex h-screen">
  <aside className="w-64 border-r">...</aside>
  <main className="flex-1 overflow-auto">...</main>
</div>
```

### 卡片悬停效果

```tsx
// 使用工具类 .card-hover
<div className="card-hover rounded-lg border bg-card p-4">
  卡片内容
</div>
```

---

## 🛠 工具类

### 文本渐变

```tsx
<h1 className="text-gradient">渐变标题</h1>
```

### 玻璃态效果

```tsx
<div className="glass">
  玻璃态背景
</div>
```

### 焦点环

所有交互元素自动获得焦点环：
```css
:focus-visible {
  outline: none;
  box-shadow: 0 0 0 2px hsl(var(--ring)), 0 0 0 4px hsl(var(--background));
}
```

---

## 🚀 快速复用指南

### 步骤 1：安装依赖

```bash
# 创建新的 Next.js 项目
npx create-next-app@latest my-project --typescript --tailwind --app

# 安装必需依赖
npm install @radix-ui/react-avatar \
            @radix-ui/react-checkbox \
            @radix-ui/react-dialog \
            @radix-ui/react-dropdown-menu \
            @radix-ui/react-label \
            @radix-ui/react-radio-group \
            @radix-ui/react-select \
            @radix-ui/react-separator \
            @radix-ui/react-tabs \
            @radix-ui/react-toast \
            clsx \
            tailwind-merge \
            lucide-react \
            class-variance-authority
```

### 步骤 2：复制全局样式

将 `app/globals.css` 的内容复制到新项目。

**关键部分：**
```css
@import "tailwindcss";

@theme {
  --color-primary-50: hsl(217 91% 95%);
  --color-primary-500: hsl(217 91% 60%);
  --color-primary-600: hsl(217 91% 55%);
  --color-primary-700: hsl(217 91% 50%);
}

@layer base {
  :root {
    /* 复制完整的 CSS 变量 */
  }
}

@layer utilities {
  /* 复制工具类 */
}
```

### 步骤 3：创建工具函数

创建 `lib/utils.ts`：
```typescript
import { clsx, type ClassValue } from "clsx"
import { twMerge } from "tailwind-merge"

export function cn(...inputs: ClassValue[]) {
  return twMerge(clsx(inputs))
}
```

### 步骤 4：复制 UI 组件

将 `components/ui/` 目录下的组件文件复制到新项目。

**推荐优先复制：**
1. `button.tsx` - 最常用的交互组件
2. `card.tsx` - 容器组件
3. `input.tsx` - 表单输入
4. `badge.tsx` - 状态指示
5. `dialog.tsx` - 对话框
6. `select.tsx` - 下拉选择

### 步骤 5：自定义主题

根据新项目需求，修改 CSS 变量：

```css
/* 修改主色（例如改为绿色系） */
--color-primary-500: 160 84% 45%;  /* 改为绿色 */

/* 修改圆角风格 */
--radius: 0.75rem;  /* 更圆 */

/* 添加自定义颜色 */
--color-accent: 330 81% 60%;  /* 粉色强调色 */
```

### 步骤 6：验证安装

```tsx
// app/page.tsx
import { Button } from "@/components/ui/button"
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card"

export default function Home() {
  return (
    <main className="min-h-screen p-8">
      <Card>
        <CardHeader>
          <CardTitle>设计系统测试</CardTitle>
        </CardHeader>
        <CardContent>
          <Button variant="default">主按钮</Button>
          <Button variant="outline">轮廓按钮</Button>
        </CardContent>
      </Card>
    </main>
  )
}
```

---

## 📚 参考资料

### 原项目文件位置

| 文件 | 路径 |
|------|------|
| 全局样式 | `app/globals.css` |
| UI 组件 | `components/ui/` |
| 工具函数 | `lib/utils.ts` |

### 外部资源

- [Tailwind CSS v4 文档](https://tailwindcss.com/docs)
- [Radix UI 文档](https://www.radix-ui.com/)
- [Lucide 图标库](https://lucide.dev/)
- [shadcn/ui（参考）](https://ui.shadcn.com/)

---

## 💡 最佳实践

1. **使用 cn() 函数合并类名**
   ```tsx
   className={cn("base-class", isActive && "active-class", className)}
   ```

2. **优先使用 CSS 变量而非硬编码颜色**
   ```tsx
   // ✅ 好
   className="text-[hsl(var(--primary))]"

   // ❌ 差
   className="text-blue-600"
   ```

3. **保持组件的 forwardRef 模式**
   ```tsx
   const Component = React.forwardRef<HTMLDivElement, Props>(
     (props, ref) => { ... }
   )
   ```

4. **使用 TypeScript 严格模式**
   ```tsx
   // tsconfig.json
   {
     "compilerOptions": {
       "strict": true
     }
   }
   ```

5. **所有交互元素支持无障碍**
   ```tsx
   <Button aria-label="关闭对话框">
     <X />
   </Button>
   ```

---

**文档版本：** v1.0
**提取自项目：** 智能信贷审核演示系统
**更新日期：** 2026-02-02
