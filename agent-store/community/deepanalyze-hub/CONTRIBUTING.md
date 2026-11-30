# 贡献指南

感谢你对 DeepAnalyze Hub 项目的关注！本文档说明如何参与贡献。

## 行为准则

请保持专业、尊重的交流态度。我们欢迎技术讨论、问题反馈和代码贡献，但不容忍任何人身攻击、骚扰或歧视行为。

## 反馈问题

- **Bug 报告**：通过 [GitHub Issues](https://github.com/leotangcw/DeepAnalyze-Hub/issues) 提交，请包含：
  - 复现步骤（API 调用 / 操作序列）
  - 期望行为 vs 实际行为
  - 后端日志片段
  - 环境信息（Hub 版本、PostgreSQL 版本、Docker / 本地部署）
- **功能建议**：标注为 `enhancement`
- **安全漏洞**：请勿公开提交 Issue，参见 [SECURITY.md](SECURITY.md) 私密上报

## 提交 Pull Request

### 准备工作

1. Fork 本仓库
2. 创建特性分支：`git checkout -b feat/your-feature`（修复用 `fix/`，文档用 `docs/`）
3. 阅读 [README-distribution.md](README-distribution.md) 了解 Hub 的整体架构

### Commit 规范

- 一个 commit 只做一件事
- Commit message 使用 conventional commits 格式：
  - `feat(hub): 描述`（新功能）
  - `fix(hub): 描述`（bug 修复）
  - `docs/chore/refactor/perf/test(ci)`
- 中文或英文均可
- **DCO**：提交即表示你确认你有权以 Apache 2.0 协议贡献此代码。建议在 commit message 末尾加 `Signed-off-by: 你的名字 <邮箱>`

### 代码质量

- TypeScript 代码必须通过 `npx tsc --noEmit`
- Hub 数据库迁移（`src/store/migrations/`）必须可前向兼容，不允许 destructive migration（除非在 PR 中明确说明并附 rollback 方案）
- 涉及 JWT / 鉴权 / 加密的改动需在 PR 中说明安全考量
- 新增 API 端点必须配置 jwtAuth 中间件（除非显式为 public 端点，需在 PR 中说明）

### 提交前自检

- [ ] `npx tsc --noEmit` 通过
- [ ] 相关单元测试通过（`npx vitest run`）
- [ ] 无 console.log / 调试代码残留
- [ ] 新增源文件已添加版权头（参见下方 License 段）
- [ ] 新增 migration 在 fresh DB 上可正确执行

## 开发环境

```bash
# 克隆 fork
git clone https://github.com/<your-fork>/DeepAnalyze-Hub.git
cd DeepAnalyze-Hub

# 安装依赖
bun install
cd frontend && bun install && cd ..

# 准备 PostgreSQL（要求 pgvector 扩展）
cp .env.example .env
# 编辑 .env：JWT_SECRET、PG_* 等

# 启动开发模式
bun run src/main.ts
```

## License

所有贡献代码将在 [Apache License 2.0](LICENSE) 协议下发布。提交 PR 即表示你同意此协议。

## 联系方式

- GitHub Issues：项目相关讨论首选
- 邮件：tangchengwen@163.com（仅限安全问题或私人沟通）
