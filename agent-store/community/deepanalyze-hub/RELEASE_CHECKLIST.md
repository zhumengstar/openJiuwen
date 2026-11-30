# DeepAnalyze 发布前检查清单

> 每次发布新版本前，逐项检查本清单。标注 ✅ 的项必须通过，⚠️ 的项需要确认。

## 1. 敏感信息扫描（必须）

### 1.1 API Key / Secret
- [ ] `git ls-files | xargs grep -rn "ghp_[a-zA-Z0-9]\{36\}"` — 无 GitHub token 泄露
- [ ] `git ls-files | xargs grep -rn "AIza[a-zA-Z0-9_-]\{35\}"` — 无 Google API key 泄露
- [ ] `git ls-files | xargs grep -rn "sk-[a-zA-Z0-9]\{40,\}"` — 无 OpenAI/Anthropic 真实 key（排除 sk-test/sk-placeholder）
- [ ] `git ls-files | xargs grep -rn "AKIA[A-Z0-9]\{16\}"` — 无 AWS key
- [ ] `git ls-files | xargs grep -rn "xoxb-"` — 无 Slack token
- [ ] `git log --all -p -S "ghp_" | head -5` — git 历史中无 token 残留
- [ ] `git log --all -p -S "AIza" | head -5` — git 历史中无 Google key 残留

### 1.2 密码 / 凭据
- [ ] 生产环境配置无弱密码 fallback（`${VAR:?msg}` 而非 `${VAR:-weakpass}`）
- [ ] 安装脚本不提供默认管理员密码（强制用户设置）
- [ ] `.env` 文件未被 git tracked（`git ls-files | grep "^\.env$"`)
- [ ] 前端登录页不显示默认密码

### 1.3 网络信息
- [ ] 无真实内网 IP（10.x.x.x / 172.16-31.x.x / 192.168.x.x，排除 127.0.0.1/0.0.0.0 和 RFC1918 示例段）
- [ ] 无真实代理地址硬编码（应从环境变量读取）
- [ ] 无公司内部域名（如 *.dsi.local、*.internal）
- [ ] 无个人邮箱（排除 noreply@anthropic.com）

### 1.4 .env 文件
- [ ] `.env` 在 `.gitignore` 中
- [ ] `.env.example` 中只有占位符（`your_key_here`），无真实值

## 2. 版权 / 品牌清理（必须）

### 2.1 第三方品牌引用
- [ ] 源代码注释中无 "Claude Code"、"CC"（作为 Claude Code 缩写）、"refcode/claude-code/"
- [ ] 无 "OpenClaw"、"CountBot"、"DAclaw"、"PioneClaw" 品牌引用
- [ ] "ClawHub" 已改为 "SkillHub"（HUB 中 claude-code/openclaw 作为格式标识符可保留）
- [ ] NOTICE 文件中第三方组件声明完整（MinerU AGPL-3.0 等）

### 2.2 第三方代码
- [ ] `old_code/` 目录不在 git tracked 中（`git ls-files old_code/ | wc -l` = 0）
- [ ] `refcode/` 目录在 `.gitignore` 中
- [ ] `.claude/` 目录在 `.gitignore` 中

### 2.3 许可证
- [ ] LICENSE 文件存在且为 Apache-2.0
- [ ] package.json 中 `"license": "Apache-2.0"`
- [ ] README 中 license 引用正确

## 3. 构建验证（必须）

- [ ] DA: `npx tsc --noEmit` 无错误
- [ ] DA: `cd frontend && npx tsc --noEmit` 无错误
- [ ] DA: `cd frontend && npx vite build` 成功
- [ ] HUB: `npx tsc --noEmit` 无错误
- [ ] HUB: `cd frontend && npx vite build` 成功

## 4. 运行时验证（必须）

- [ ] DA 启动后 `curl localhost:21000/api/health` 返回 `{"status":"ok"}`
- [ ] HUB 启动后 `curl localhost:22000/api/health` 返回 `{"status":"ok"}`
- [ ] 前端加载无控制台错误（Playwright consoleErrors = 0）

## 5. 功能验证（建议）

- [ ] 基本对话正常（发消息 → 收到回复）
- [ ] EventTimeline 渲染正确（思考 + 工具调用 + 正文交替）
- [ ] 刷新页面后 events 持久化（events count 不变）
- [ ] 工具调用正常执行（bash echo test）
- [ ] webSearch scope 过滤工作（webSearch=false 时 web 工具不可用）

## 6. 版本号一致性（必须）

- [ ] DA `package.json` 版本号更新
- [ ] HUB `package.json` 版本号更新
- [ ] Git tag 已创建
- [ ] GitHub release 已发布

## 7. 安全加固（建议）

- [ ] 生产环境 JWT_SECRET / JWT_REFRESH_SECRET 通过环境变量设置
- [ ] ADMIN_PASSWORD 通过环境变量设置（或首次启动随机生成）
- [ ] PG_PASSWORD 通过环境变量设置（生产 compose 不提供 fallback）
- [ ] Docker 镜像使用官方源（非第三方代理如 docker.1ms.run）
- [ ] User-Agent 使用 `DeepAnalyze/版本号`（非浏览器伪装）

## 自动化扫描

可使用以下命令快速扫描：

```bash
# 一键扫描敏感信息（在项目根目录执行）
grep -rn --include="*.ts" --include="*.tsx" --include="*.py" --include="*.yaml" --include="*.yml" --include="*.sh" \
  "ghp_\|AIza\|AKIA\|xoxb-\|sk-[a-zA-Z0-9]\{40\}" \
  src/ frontend/src/ deploy/ scripts/ config/ 2>/dev/null | grep -v node_modules | grep -v "\.test\."

# 检查 .env 是否被 tracked
git ls-files | grep -E "^\.env$"

# 检查 old_code/ 残留
git ls-files old_code/ | wc -l
```
