# 自动碎片模板（dryrun/_template）

`manifest.template.ts` 是自动生成 writing 碎片（`dryrun/<slug>/manifest.ts`）的模板，
由 `dryrun/scripts/gen-fragment.mjs` 在发布后注入生成。本目录经 git 管理（受控层），
生成物为服务器派生层（untracked，可删可重建）。

## Token 清单（勿改名）

| Token | 注入值 | 注入方式 |
|---|---|---|
| `__AGENT_ID__` | definition_json 的 agentId | `JSON.stringify`（字符串自带引号） |
| `__AGENT_NAME__` | 智能体中文名 | `JSON.stringify` |
| `__AGENT_DESC__` | 描述（可空串） | `JSON.stringify` |
| `__ENABLE_TRACE__` | `capabilities.traceability` 数组非空 → `true`/`false` | 原样注入（非字符串） |
| `__ENABLE_EXPLAIN__` | `capabilities.thought_chain === true` → `true`/`false`（思维链并入可解释性页签） | 原样注入 |
| `__ENABLE_QA__` | `capabilities.quality_gate === true` → `true`/`false` | 原样注入 |
| `__ENABLE_RATING__` | `capabilities.rating === true` → `true`/`false` | 原样注入 |
| `__IS_EDD__` | def 技能集含 EDD 章节技能 → `true`/`false`（EDD profile:renderBody 接共享 CitationReportBody + tskIdTicketFallback） | 原样注入 |
| `__CHAPTERS_JSON__` | sections 按序映射 `[{id:"chapter_ch1",label:"…"},…]` | `JSON.stringify` 数组 |

> 历史注记：旧表的 `__ENABLE_THOUGHT__` 已被 `__ENABLE_EXPLAIN__` 取代（thought_chain 勾选
> 直接驱动 explainability 页签，不再单独出思维链 token）。

## 规则

1. **注入统一 `JSON.stringify`**：字符串值自带引号且自动转义（含 U+2028/U+2029），
   模板 token 一律**裸写不加引号**（`const X = __X__;`）。
2. **tsc 不参与**：本模板含裸 token 非合法 TS，`user/tsconfig.json` 已 `exclude` 本单文件；
   生成物落盘前由生成器做单文件 `tsc --noEmit` 校验兜底（坏生成物进 `_quarantine/`）。
3. **glob 不注册**：`fragmentRegistry.ts` 的 glob 模式已排除 `_template/**`。
4. **改模板走 PR**：`.gen.json` 记录 tplHash，模板变更后由 cron 兜底全量再生成。
5. **welcomeCard 省略**：v3 writing 模式缺省用宿主默认欢迎卡，无需模板声明。

## 思考流（批3 step3，2026-09-10）

思考气泡是**框架级通用能力**：组件在 `user/src/components/writingKit/ThinkingBubble`，
渲染接线在框架层（WritingAgentView / MessageRenderer 按 `phase==='thinking'` 统一拦截）。
碎片/模板**无需任何声明**——后端透传 thinking 事件即自动展示（新发布智能体免再生成）。
思考内容不落库（刷新不回看）。
