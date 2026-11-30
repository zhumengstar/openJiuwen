# fund-collection — 资金归集

| 项目 | 值 |
|------|-----|
| 中文名 | 资金归集（低码适配版） |
| skill-id | `fund-collection` |
| 版本 | **1.0.0** |
| 做什么 | 查理财余额 → 不足则从银行卡归集 → 成功后 **Handoff** |
| 不做什么 | 不做产品推荐、**不执行申购** |
| 生产桥接 | 宿主 Java `VersatileClient`（或等价 HTTP） |
| 自测 | 完整包内 Python Mock + pytest / CLI |

一句话：**只负责把钱归集够，交给下游购买 Skill。**

---

## 快速开始（自测）

```powershell
pip install pytest
python -m pytest tests/unit -q
python -m pytest tests/e2e -q
python tests/fund_collection_cli_test.py --script "我要买10000元产品A产品;yes;yes;yes"
```

真实 Versatile 对接时用环境变量覆盖（默认均为明显假值，仅 Mock）：

| 变量 | 默认 | 说明 |
|------|------|------|
| `VERSATILE_AGENT_ID` | `mock-agent-id` | Agent 标识 |
| `VERSATILE_PROJECT_ID` | `mock_project_id` | 项目标识 |
| `VERSATILE_URL` | `https://__YOUR_VERSATILE_HOST__:__YOUR_PORT__/v1/...` | 会话 URL 模板 |

完整步骤见 [`资金归集Skill测试和部署指导文档.md`](./docs/资金归集Skill测试和部署指导文档.md)。

---

## 文档分层（渐进披露）

| 层级 | 给谁看 | 文件 |
|------|--------|------|
| **L1 触发** | Agent | `SKILL.md` frontmatter（`name` + `description`） |
| **L2 指令** | Agent | `SKILL.md` 正文（工作流、HITL、边界） |
| **L3 契约** | Agent 按需 `readFile` | `resources/contracts/`、`schemas/`、`examples/` |
| **人类运维** | 开发 / QA | 本 README、部署指导、`docs/` |

`SKILL.md` **不含**安装、打包、pytest、CLI。

---

## 目录

```text
SKILL.md                 # Agent 入口（渐进披露）
metadata.json            # 商店 / 打包元数据
resources/               # 契约 · Schema · 演示数据
scripts/runtime/         # Python 参考运行时（含 Mock）
examples/                # 标准 I/O
tests/unit/              # pytest 单测（test_*.py）
tests/e2e/               # 端到端 + testcases/testcase-NN + CLI
tests/fund_collection_cli_test.py  # CLI 自测入口
docs/                    # 需求、部署指导等（人读）
```

测试索引：[`tests/README.md`](./tests/README.md)。
