# AAS托管账务管理系统 - 前端应用

## 项目介绍

这是一个基于React 18 + Vite + TypeScript构建的AAS（Asset Administration System）托管账务管理系统前端应用。

## 技术栈

- **React 18**: UI框架
- **Vite 6**: 构建工具
- **TypeScript**: 类型安全
- **TailwindCSS 3**: CSS框架
- **React Router 7**: 路由管理
- **Zustand 5**: 状态管理
- **Axios**: HTTP客户端
- **Recharts**: 图表库
- **Lucide React**: 图标库

## 功能模块

1. **首页仪表盘** - 系统概览、关键指标、数据统计
2. **投资组合管理** - 组合列表、新增编辑、详情查看
3. **交易管理** - 交易录入、交易列表、筛选查询
4. **估值管理** - 每日估值、估值历史、净值查看
5. **对账管理** - 对账任务、对账结果、差异分析
6. **养老金支付** - 支付申请、支付审批、支付记录
7. **报表中心** - 各类统计报表、导出功能

## 快速开始

### 1. 安装依赖

```bash
npm install
```

### 2. 启动开发服务器

确保后端服务已经在 `http://localhost:8000` 运行：

```bash
npm run dev
```

应用将在 `http://localhost:5173` 启动。

### 3. 构建生产版本

```bash
npm run build
```

### 4. 预览生产版本

```bash
npm run preview
```

## 项目结构

```
frontend/
├── src/
│   ├── components/       # 可复用组件
│   ├── layouts/          # 布局组件
│   ├── pages/            # 页面组件
│   │   ├── Dashboard/    # 首页仪表盘
│   │   ├── Portfolio/    # 投资组合管理
│   │   ├── Transaction/  # 交易管理
│   │   ├── Valuation/    # 估值管理
│   │   ├── Reconciliation/  # 对账管理
│   │   ├── PensionPayment/  # 养老金支付
│   │   └── ReportCenter/    # 报表中心
│   ├── services/         # API服务层
│   ├── stores/           # Zustand状态管理
│   ├── App.tsx          # 应用入口
│   ├── routes.tsx       # 路由配置
│   └── main.tsx         # React入口
├── public/              # 静态资源
├── package.json
├── tailwind.config.js   # Tailwind配置
├── vite.config.ts       # Vite配置
└── tsconfig.json        # TypeScript配置
```

## 后端API

应用连接后端服务在 `http://localhost:8000`，主要API端点：

- `GET /api/portfolios` - 获取投资组合列表
- `POST /api/portfolios` - 创建投资组合
- `GET /api/transactions` - 获取交易列表
- `POST /api/transactions` - 创建交易
- `GET /api/valuations` - 获取估值列表
- `POST /api/run-daily-valuation` - 执行每日估值
- `GET /api/reconciliations` - 获取对账列表
- `POST /api/run-reconciliation` - 执行对账
- `GET /api/pension-payments` - 获取养老金支付列表
- `POST /api/pension-payments` - 创建养老金支付

## 设计风格

- **主色调**: #1a365d (深蓝)
- **强调色**: #2b6cb0 (蓝色), #ed8936 (橙色)
- **字体**: Noto Sans SC
- **布局**: 左侧导航 + 右侧内容区，卡片式布局
- **图标**: Lucide图标库

## 许可证

MIT
