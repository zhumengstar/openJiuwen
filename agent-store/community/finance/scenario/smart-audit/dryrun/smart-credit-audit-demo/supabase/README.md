# 数据库集成测试说明

## 前置条件

本测试需要连接到真实的 Supabase 数据库。在运行测试前，请确保：

### 1. 安装 Supabase CLI

```bash
npm install -g supabase
```

### 2. 启动本地 Supabase 实例

```bash
supabase start
```

这将启动本地 Supabase 实例（需要 Docker）。

### 3. 执行 Schema 和种子数据

```bash
# 执行 Schema
supabase db reset

# 或手动执行
psql -h localhost -p 54322 -U postgres -d postgres -f supabase/schema.sql
psql -h localhost -p 54322 -U postgres -d postgres -f supabase/seed.sql
```

### 4. 设置环境变量

创建 `.env.local` 文件：

```env
SUPABASE_URL=http://localhost:54321
SUPABASE_ANON_KEY=__YOUR_ANON_KEY__
```

本地 Supabase 的 anon key 可以通过以下命令获取：

```bash
supabase status
```

## 运行测试

### 运行所有测试

```bash
npm test
```

### 仅运行数据库集成测试

```bash
npm test tests/integration/database.test.ts
```

### Watch 模式

```bash
npm run test:watch
```

## 测试内容

数据库集成测试验证以下内容：

1. ✅ 13 张表结构正确
2. ✅ 种子数据完整（4 角色、4 用户、3 阶段、9 状态等）
3. ✅ 外键关系正确
4. ✅ 客户甲的演示数据完整（8 项材料、3 页银行流水）
5. ✅ OCR 解析结果存在
6. ✅ 校验结果包含通过和不通过的规则
7. ✅ 操作日志可追溯
8. ✅ 打回原因预定义
9. ✅ 通知记录正确

## 故障排查

### 测试失败：连接拒绝

确保 Supabase 本地实例正在运行：

```bash
supabase status
```

### 测试失败：表不存在

重新执行 Schema：

```bash
supabase db reset
```

### 测试失败：数据不匹配

检查种子数据是否正确执行：

```bash
psql -h localhost -p 54322 -U postgres -d postgres -c "SELECT COUNT(*) FROM applications;"
```

应该返回 10 条记录。

## 注意事项

- 这是**集成测试**，需要真实数据库连接
- 测试不会修改数据库（只读查询）
- 每次 `supabase db reset` 会重新创建数据库和种子数据
- 演示环境应使用相同的 Schema 和种子数据
