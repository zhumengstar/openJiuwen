# 社区 PR 提交清单 — fund-collection（agent-store）

> 仓库：`https://gitcode.com/openJiuwen/agent-store`（社区主仓；个人 fork 请替换为自己的仓库地址）
> 分支：**`main`**
> 落盘路径：`community/finance/workshop/skills/fund-collection/`
> 原则：**单 Skill 单 PR**

---

## 1. PR 包含范围

| 路径 | 说明 |
|------|------|
| `community/finance/workshop/skills/fund-collection/` | 本 Skill 全部契约与文档 |
| `community/finance/workshop/skills/README.md` | 索引增加本 Skill 一行 |

## 2. PR 不包含

- 其他 Skill 的修改
- `.env`、API Key
- `target/`、`node_modules/`、`dist/`、`__pycache__/`、`tests/logs/`、`.pytest_cache/`

## 3. 提交前自检

1. `python -m pytest tests/unit -q` 全绿
2. `python -m pytest tests/e2e -q` 全绿
3. `python tests/fund_collection_cli_test.py --script "我要买10000元产品A产品;yes;yes;yes"` 走通 happy path
4. 确认无真实卡号 / 姓名 / 手机号等敏感数据（demo 数据均为假值）

## 4. 工作流

1. 基于 `main` 创建 `feat/fund-collection-skill`
2. push 后提 PR → `main`
3. 标题：`feat(finance): add fund-collection skill (collection-only + handoff)`
