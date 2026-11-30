# 📘 Supabase 完整配置指南

本指南将一步一步教你如何配置 Supabase 数据库和 API Key。

---

## 第一步：创建 Supabase 项目

### 1.1 注册/登录 Supabase

1. 打开浏览器，访问：https://supabase.com/
2. 点击右上角 **"Sign In"** 或 **"Start your project"**
3. 选择登录方式：
   - GitHub（推荐）
   - Google
   - Email

### 1.2 创建新项目

1. 登录后，点击 **"New Project"** 按钮
2. 填写项目信息：
   ```
   Project Name:        credit-review-demo
   Database Password:   输入一个强密码（至少12位，包含大小写字母、数字、特殊字符）
   Region:             选择最近的区域（例如：Northeast Asia (Tokyo)）
   Pricing Plan:       选择 "Free" 免费计划
   ```
3. 点击 **"Create new project"** 按钮
4. 等待 2-3 分钟，项目创建完成

---

## 第二步：获取 API Keys

### 2.1 找到 API Keys

1. 在 Supabase 控制台左侧菜单，点击 **"Settings"** （齿轮图标）
2. 点击 **"API"** 选项卡
3. 你会看到以下信息：

```
Project URL:
https://__YOUR_PROJECT_URL__.supabase.co

API Keys:
┌─────────────────────────────────────────────────────────┐
│ anon public                                              │
│ __YOUR_JWT_TOKEN__                  │
│ This key is safe to use in a browser if you have        │
│ enabled Row Level Security for your tables.             │
└─────────────────────────────────────────────────────────┘

┌─────────────────────────────────────────────────────────┐
│ service_role secret                                      │
│ __YOUR_JWT_TOKEN__                  │
│ This key has the ability to bypass Row Level Security.  │
│ Never share it publicly.                                │
└─────────────────────────────────────────────────────────┘
```

### 2.2 复制 Keys

**重要提示：** 不要关闭这个页面，我们马上就要用到这些 Keys！

---

## 第三步：配置本地环境变量

### 3.1 打开项目目录

打开命令提示符（CMD）或 PowerShell，执行：

```bash
cd smart-credit-audit-demo
```

### 3.2 编辑 .env.local 文件

**方式 1：使用记事本**
```bash
notepad .env.local
```

hjgqwrsdjowrzh

**方式 2：使用 VS Code**
```bash
code .env.local
```

### 3.3 填写配置信息

将 `.env.local` 文件内容**完全替换**为：

```env
# Supabase Configuration
# 从 Supabase 控制台 Settings > API 复制以下信息

# Project URL (格式：https://xxxxx.supabase.co)
NEXT_PUBLIC_SUPABASE_URL=__YOUR_PROJECT_URL__

# anon public key (以 eyJhbGciOiJIUzI1NiI 开头的长字符串)
NEXT_PUBLIC_SUPABASE_ANON_KEY=__YOUR_ANON_PUBLIC_KEY__

# service_role key (仅服务器端使用，不要泄露！)
SUPABASE_SERVICE_KEY=__YOUR_SERVICE_ROLE_KEY__
```

**示例（替换为你自己的值）：**
```env
# Supabase Configuration
NEXT_PUBLIC_SUPABASE_URL=https://__YOUR_PROJECT_URL__.supabase.co
NEXT_PUBLIC_SUPABASE_ANON_KEY=__YOUR_JWT_TOKEN__
SUPABASE_SERVICE_KEY=__YOUR_JWT_TOKEN__
```

### 3.4 保存文件

- 记事本：按 `Ctrl + S` 保存并关闭
- VS Code：按 `Ctrl + S` 保存

---

## 第四步：创建数据库 Schema

### 4.1 打开 SQL 编辑器

1. 回到 Supabase 控制台
2. 左侧菜单点击 **"SQL Editor"** （数据库图标）
3. 点击 **"New query"** 创建新查询

### 4.2 执行 Schema 脚本

1. 打开项目文件 `supabase/schema.sql`
2. **完整复制**文件内容（约 400 行）
3. 粘贴到 Supabase SQL 编辑器
4. 点击右下角 **"Run"** 按钮（或按 `Ctrl + Enter`）
5. 等待执行完成，应该显示 **"Success. No rows returned"**

### 4.3 验证表创建

1. 左侧菜单点击 **"Table Editor"**
2. 你应该看到 13 张表：
   ```
   ✓ roles
   ✓ users
   ✓ stages
   ✓ statuses
   ✓ applications
   ✓ material_types
   ✓ materials
   ✓ material_files
   ✓ ocr_results
   ✓ validation_results
   ✓ operation_logs
   ✓ rejection_reasons
   ✓ notifications
   ```

---

## 第五步：插入演示数据

### 5.1 执行 Seed 脚本

1. 在 SQL 编辑器，点击 **"New query"**
2. 打开项目文件 `supabase/seed.sql`
3. **完整复制**文件内容
4. 粘贴到 Supabase SQL 编辑器
5. 点击 **"Run"** 按钮
6. 等待执行完成，应该显示成功信息

### 5.2 验证数据插入

1. 点击 **"Table Editor"**
2. 点击 `applications` 表
3. 你应该看到 **10 条申请记录**，包括：
   ```
   CR0000000002 - 客户甲（待审核）
   CR0000000003 - 客户戊（已通过）
   CR0000000004 - 客户辛（已通过）
   ...
   ```

---

## 第六步：配置存储（Storage）

### 6.1 创建存储桶

1. 左侧菜单点击 **"Storage"**
2. 点击 **"New bucket"** 按钮
3. 填写信息：
   ```
   Name:        material-files
   Public:      ✓ 勾选（公开访问）
   ```
4. 点击 **"Create bucket"**

### 6.2 上传演示材料（可选）

如果要上传真实文件：

1. 点击 `material-files` 存储桶
2. 点击 **"Upload file"**
3. 选择 `docs/展示材料/材料审核/流水/` 目录下的图片
4. 上传完成后，复制文件 URL

---

## 第七步：验证配置

### 7.1 重启开发服务器

```bash
# 停止当前运行的服务器（如果有）
# 按 Ctrl + C

# 启动开发服务器
npm run dev
```

### 7.2 检查启动日志

应该看到：
```
▲ Next.js 16.1.4 (Turbopack)
- Local:         http://localhost:3000
- Network:       http://__YOUR_IP_ADDRESS__:3000

✓ Starting...
✓ Ready in 8.7s
```

**如果出现错误：**
- 检查 `.env.local` 文件是否保存
- 检查 API Keys 是否完整复制（没有多余空格）
- 重启终端并重新运行 `npm run dev`

### 7.3 访问应用

1. 打开浏览器
2. 访问：http://localhost:3000
3. 你应该看到首页，显示 4 个统计卡片

### 7.4 测试数据库连接

**方法 1：查看浏览器开发者工具**
```
按 F12 打开开发者工具
查看 Console 标签
应该没有错误信息
```

**方法 2：查看申请列表**
```
首页应该显示 10 条申请记录
包括客户甲的申请（黄色高亮）
```

---

## 常见问题排查

### 问题 1：`supabaseUrl is required`

**原因：** 环境变量未正确配置

**解决：**
1. 检查 `.env.local` 文件是否存在
2. 检查变量名是否包含 `NEXT_PUBLIC_` 前缀
3. 重启开发服务器

### 问题 2：`getaddrinfo ENOTFOUND xxx.supabase.co`

**原因：**
- Project URL 错误
- 网络连接问题
- Supabase 项目未完成创建

**解决：**
1. 在 Supabase 控制台确认项目状态为 "Active"
2. 重新复制 Project URL（不要包含多余空格）
3. 检查网络连接
4. 尝试访问 Supabase URL（在浏览器中打开 `__YOUR_PROJECT_URL__/rest/v1/`）

### 问题 3：`401 Unauthorized` 或 `Invalid API key`

**原因：** API Key 错误

**解决：**
1. 重新复制 API Keys（从 Settings > API）
2. 确保复制的是完整的 JWT token（很长的字符串）
3. 检查是否复制了 `anon public` key（不是 service_role）
4. 重启开发服务器

### 问题 4：数据库表不存在

**原因：** Schema 脚本未执行或执行失败

**解决：**
1. 在 SQL 编辑器重新执行 `schema.sql`
2. 检查执行结果是否有错误
3. 在 Table Editor 确认表是否创建

### 问题 5：No rows returned

**原因：** Seed 数据未插入

**解决：**
1. 在 SQL 编辑器执行 `seed.sql`
2. 检查 `applications` 表是否有数据
3. 如果表为空，重新执行 seed 脚本

---

## 验证检查清单

完成配置后，请确认：

- [ ] ✅ Supabase 项目状态为 "Active"
- [ ] ✅ `.env.local` 文件包含 3 个环境变量
- [ ] ✅ `NEXT_PUBLIC_SUPABASE_URL` 格式正确（https://xxx.supabase.co）
- [ ] ✅ `NEXT_PUBLIC_SUPABASE_ANON_KEY` 是完整的 JWT（很长）
- [ ] ✅ 数据库有 13 张表
- [ ] ✅ `applications` 表有 10 条记录
- [ ] ✅ `material-files` 存储桶已创建
- [ ] ✅ 开发服务器启动成功（无错误）
- [ ] ✅ 浏览器访问 http://localhost:3000 正常显示
- [ ] ✅ 首页显示申请列表（10 条记录）

---

## 下一步

配置完成后，你可以：

1. **运行 E2E 测试：**
   ```bash
   npm run test:e2e
   ```

2. **运行单元测试：**
   ```bash
   npm test
   ```

3. **体验完整演示流程：**
   - 访问首页
   - 点击客户甲的申请
   - 进入材料审核页面
   - 查看 OCR 解析结果
   - 打回补件
   - 上传新材料
   - 二次审核通过

---

## 需要帮助？

如果遇到任何问题，请：

1. 查看 Supabase 控制台的 **Logs** 页面
2. 查看浏览器开发者工具 Console 的错误信息
3. 查看终端的错误日志
4. 参考本指南的"常见问题排查"部分

---

**配置完成！** 🎉

现在你的 Supabase 数据库已经完全配置好，可以开始使用了！
