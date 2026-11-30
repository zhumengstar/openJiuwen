# 贡献指南

感谢你对 DeepAnalyze 项目的关注！本文档说明如何参与贡献。

## 行为准则

请保持专业、尊重的交流态度。我们欢迎技术讨论、问题反馈和代码贡献，但不容忍任何人身攻击、骚扰或歧视行为。

## 反馈问题

- **Bug 报告**：通过 [GitHub Issues](https://github.com/leotangcw/DeepAnalyze/issues) 提交，请使用 Bug 模板并附上：
  - 复现步骤（具体到命令/操作）
  - 期望行为 vs 实际行为
  - 后端日志片段（`/tmp/da_debug*.log` 相关行）
  - 环境信息（DA 版本、操作系统、Docker / 本地部署）
- **功能建议**：同样通过 Issues，标注为 `enhancement`
- **安全漏洞**：请勿公开提交 Issue，参见 [SECURITY.md](SECURITY.md) 私密上报

## 提交 Pull Request

### 准备工作

1. Fork 本仓库
2. 创建特性分支：`git checkout -b feat/your-feature` （修复用 `fix/`，文档用 `docs/`）
3. 阅读项目核心规范（[`CLAUDE.md`](CLAUDE.md)），尤其是：
   - **通用性优先**：核心 Agent 系统不内置任何领域特定逻辑
   - **分层优化原则**：L1 工具层问题不要用 L2 提示词解决
   - **测试文件组织**：所有测试放 `tests/`，不散放 `src/`

### Commit 规范

- 一个 commit 只做一件事（清理、修复、优化分离）
- Commit message 使用 conventional commits 格式：
  - `feat(scope): 描述`（新功能）
  - `fix(scope): 描述`（bug 修复）
  - `docs/chore/refactor/perf/test(ci)`
- 中文或英文均可，保持简洁清晰
- **DCO（Developer Certificate of Origin）**：提交即表示你确认你有权以 Apache 2.0 协议贡献此代码。建议在 commit message 末尾加 `Signed-off-by: 你的名字 <邮箱>`

### 代码质量

- TypeScript 代码必须通过 `npx tsc --noEmit` 类型检查
- 涉及核心模块的改动需补充或更新对应的 `tests/*.test.ts`
- 不要引入不必要的依赖；新依赖需在 PR 说明中列出 license 兼容性（必须为 MIT/BSD/Apache-2.0/ISC 等宽松协议）

### 提交前自检

- [ ] `npx tsc --noEmit` 通过
- [ ] 相关单元测试通过（`DA_TEST_DB=1 npx vitest run tests/your-test.test.ts`）
- [ ] 无 console.log / 调试代码残留
- [ ] 新增源文件已添加版权头（参见下方 License 段）

## 开发环境

参见 [README.md](README.md) 的「基础设施」章节。简要流程：

```bash
# 克隆 fork
git clone https://github.com/<your-fork>/DeepAnalyze.git
cd DeepAnalyze

# 安装依赖
bun install
cd frontend && bun install && cd ..

# 准备 PostgreSQL（要求 pgvector 扩展）
# 参见 docker-compose.dev.yml 或 .env 配置

# 启动开发模式
python3 start.py --dev
```

## License

所有贡献代码将在 [Apache License 2.0](LICENSE) 协议下发布。提交 PR 即表示你同意此协议。

## 联系方式

- GitHub Issues：项目相关讨论首选
- 邮件：tangchengwen@163.com（仅限安全问题或私人沟通）
