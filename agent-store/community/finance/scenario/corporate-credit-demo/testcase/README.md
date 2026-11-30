# 测试用例说明

本目录说明 `corporate-credit-demo` 的验证方式与关键测试点。演示工程以「可运行 + 可解释」为目标，重点验证智能体协同链路、评分分级、人工复核分流与全链路溯源四类行为。

## 一、静态校验

在工程根目录执行，校验 agent 与 dryrun 后端可正常编译：

```bash
python -m py_compile agent/*.py dryrun/backend/*.py
```

应无报错输出。

## 二、评分分级验证

`agent/tools.credit_score` 为确定性量化，可复现。内置 3 家模拟企业预期结果：

| 企业 | 风险等级 | 预期流转 | 关键依据 |
| --- | --- | --- | --- |
| 示例精密制造有限公司 | 低 | 自动审批放款 | 评分 ≥ 80、无红线 |
| 示例纺织科技有限公司 | 中 | 人工复核 | 60 ≤ 评分 < 80 |
| 示例贸易集团有限公司 | 高 | 强制人工终审/拒绝 | 失信 + 资产负债率超红线 |

可在工程根目录用如下命令复测：

```bash
python -c "from agent import tools; cs=tools.load_companies(); \
from agent.tools import calculate_financial_metrics, credit_score; \
[print(c['name'], credit_score(c, calculate_financial_metrics(c))['score']) for c in cs]"
```

## 三、接口冒烟测试

启动服务后（见 `dryrun/README.md`），可用以下命令逐项验证：

```bash
# 健康检查
curl http://127.0.0.1:5310/api/health

# 企业列表
curl http://127.0.0.1:5310/api/companies

# 发起申请（返回 job_id）
curl -X POST http://127.0.0.1:5310/api/apply \
  -H "Content-Type: application/json" \
  -d '{"company_name":"示例精密制造有限公司","loan_amount":1000,"loan_purpose":"流动资金贷款"}'

# 查询进度（轮询到 done 或 pending_review）
curl http://127.0.0.1:5310/api/progress/<job_id>

# 查询结果（done 后）
curl http://127.0.0.1:5310/api/result/<job_id>

# 人工复核（pending_review 状态，decision 三选一）
curl -X POST http://127.0.0.1:5310/api/review/<job_id> \
  -H "Content-Type: application/json" \
  -d '{"decision":"approved"}'
```

## 四、人工复核分流

| 决策值 | 含义 | 放款结果 |
| --- | --- | --- |
| `approved` | 审批通过 | 生成放款凭证 |
| `approved_with_condition` | 附条件通过 | 生成放款凭证 |
| `rejected` | 审批拒绝 | 不放款 |

## 五、全链路溯源

审批完成后查看 `/api/result/<job_id>` 返回的 `state.events`，应包含各智能体的操作与决策事件（进件核验、工商采集、财报解析、信用评分、反欺诈、合规校验、财务核验、放款核准等），数据来源与结论可追溯。

> 说明：`dataset/companies.json` 为手工构造的脱敏模拟数据；`skills/`、`mcp/`、`tools/`、`model/` 为本场景预留目录，当前无独立内容。