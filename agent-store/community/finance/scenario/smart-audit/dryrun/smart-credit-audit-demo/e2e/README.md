# E2E 测试说明

## 完整演示流程测试

本目录包含智能信贷审核系统的端到端（E2E）测试，使用 Playwright 框架。

### 测试文件结构

```
e2e/
├── helpers/
│   ├── test-data.ts       # 测试数据常量（用户、申请、材料）
│   └── auth.ts            # 角色切换辅助函数
└── demo-flow/
    └── complete-flow.spec.ts  # 7步完整演示流程测试
```

### 7 步完整演示流程

完整演示流程测试覆盖以下场景：

1. **录审专员查看工作台** - 验证工作台布局、功能卡片、申请列表
2. **进入客户甲的材料审核** - 导航到材料审核页面，验证材料列表
3. **查看银行流水解析结果** - 验证解析数据显示、表格渲染
4. **查看校验结论（不通过）** - 验证校验失败状态、失败原因
5. **打回补件** - 执行打回操作，验证确认对话框、成功提示
6. **切换到客户经理上传新材料** - 角色切换、上传文件、提交补件
7. **切换回录审专员二次审核通过** - 再次审核、验证通过、流程流转

### 运行测试

```bash
# 运行所有 E2E 测试
npm run test:e2e

# 使用 UI 模式运行（可视化调试）
npm run test:e2e:ui

# 使用 Debug 模式运行（逐步调试）
npm run test:e2e:debug

# 仅运行完整流程测试
npm run test:e2e e2e/demo-flow/complete-flow.spec.ts
```

### TDD 说明

**当前状态：RED（测试失败）**

这些测试是在功能实现之前编写的（TDD 的第一步）。测试当前会失败，因为：

- 页面组件尚未创建
- API 路由尚未实现
- 数据库表尚未创建
- 角色切换逻辑尚未实现

**预期失败原因：**

- `page.goto('/')` 可能返回 404
- 元素选择器找不到对应的 DOM 节点
- 功能按钮不存在
- 导航路由未定义

**下一步（GREEN）：**

实现所有功能代码，使测试通过：

1. 创建页面组件（工作台、材料审核、材料上传）
2. 实现数据库 Schema 和种子数据
3. 实现 API 路由（获取申请列表、材料审核、打回补件等）
4. 实现角色切换逻辑
5. 实现文件上传功能

**最后一步（REFACTOR）：**

重构代码，提高可维护性，保持测试通过。

### 测试数据

所有测试数据定义在 `e2e/helpers/test-data.ts`：

- **测试用户（4个角色）：** RFV（录审专员）、MJU（客户经理）、YHN（审批专家）、员工甲（业务专家）
- **测试申请：** CR0000000002（客户甲的个人信贷申请）
- **测试材料：** 银行流水（包含反光问题的 bad case 和正常的 good case）

### 辅助函数

#### `loginAsRole(page, roleCode)`

直接登录为指定角色（演示系统跳过登录流程）

```typescript
await loginAsRole(page, TEST_USERS.REVIEW_OFFICER.roleCode)
```

#### `switchRole(page, roleCode)`

切换到指定角色

```typescript
await switchRole(page, TEST_USERS.CUSTOMER_MANAGER.roleCode)
```

#### `verifyCurrentRole(page, roleCode)`

验证当前角色是否正确

```typescript
await verifyCurrentRole(page, TEST_USERS.REVIEW_OFFICER.roleCode)
```

### 注意事项

1. **测试文件路径**：测试中使用了本地文件路径上传测试图片，确保路径正确
2. **超时设置**：某些步骤（如文件上传）设置了较长的超时时间（15秒）
3. **浏览器兼容性**：测试配置为在 Chromium 和 Firefox 上运行
4. **并发执行**：测试默认并行运行（`fullyParallel: true`）

### Playwright 配置

详细配置见 `playwright.config.ts`：

- 测试目录：`./e2e`
- 基础 URL：`http://localhost:3000`
- 自动启动开发服务器
- 失败时自动截图
- 失败重试时记录 trace

### 持续集成

在 CI 环境中运行时：

- 失败重试 2 次（`retries: 2`）
- 单线程运行（`workers: 1`）
- 禁止 `test.only`（`forbidOnly: true`）

### 调试技巧

```bash
# 使用 UI 模式可视化测试执行过程
npm run test:e2e:ui

# 使用 Debug 模式逐步调试
npm run test:e2e:debug

# 查看测试报告（自动生成 HTML 报告）
npx playwright show-report
```
