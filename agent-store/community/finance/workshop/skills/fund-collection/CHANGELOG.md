# Changelog

## 1.0.0 — 2026-07-14

首次发布。

### 功能
- 资金归集（collection-only + Handoff）：查理财余额 → 不足则从银行卡归集 → 成功后 Handoff 给下游购买 Skill；不做产品推荐、不执行申购
- 5 类 HITL 确认：`COLLECTION_PROMPT` / `AMOUNT_ADJUSTMENT` / `PLAN` / `TRANSFER` / `TRANSFER_RECOVERY`
- SKILL.md 渐进披露：仅保留 Agent 触发元数据 + 执行指令；安装/打包/测试位于部署文档与 README
- 完整包 / 契约包双 Profile 打包（`scripts/package-skill.ps1`）
- CLI 自测入口 `tests/fund_collection_cli_test.py`
- 低码对接：宿主 Java `VersatileClient`（或等价 HTTP）
- `metadata.json` 商店元数据、`examples/` 标准 I/O、T1–T10 端到端用例、pytest 单测
