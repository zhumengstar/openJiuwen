# 代码自检报告

- 规则配置：full（gate=官方 CodeCheck 对齐，full=完整规范）
- 扫描文件数：51
- 发现问题数：107
- 仓规版本：1.0.11（source=cache）
- 规则同步：规则已是最新 1.0.11

## 按规则来源统计

| 来源 | 问题数 |
|---|---|
| 标准 CodeCheck（Python） | 107 |

## 严重级别统计

- minor: 107

## 标准 CodeCheck（Python）（107）

规则命中 Top：
- `G.TES.02` × 107

### 1. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:31`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
30|         dep_ftp, loan_ftp = run_ftp_pricing(sim.deposits, sim.loans, base)
>> 31|         assert len(dep_ftp) == len(sim.deposits)
   32|         assert len(loan_ftp) == len(sim.loans)
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 2. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:32`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
31|         assert len(dep_ftp) == len(sim.deposits)
>> 32|         assert len(loan_ftp) == len(sim.loans)
   33|         assert "ftp_rate" in dep_ftp.columns
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 3. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:33`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
32|         assert len(loan_ftp) == len(sim.loans)
>> 33|         assert "ftp_rate" in dep_ftp.columns
   34|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 4. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:37`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
36|         profit_result = aggregate_customer_profit(dep_ftp, loan_ftp)
>> 37|         assert len(profit_result.customer_profit) > 0
   38|         assert "eva" in profit_result.customer_profit.columns
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 5. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:38`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
37|         assert len(profit_result.customer_profit) > 0
>> 38|         assert "eva" in profit_result.customer_profit.columns
   39|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 6. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:42`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
41|         summary = profit_result.summary()
>> 42|         assert summary["n_customers"] > 0
   43|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 7. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:56`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
55|         )
>> 56|         assert set(scenarios.keys()) == {"up", "down"}
   57|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 8. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:63`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
62|         )
>> 63|         assert len(charts) == 3
   64|         for path in charts.values():
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 9. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:65`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
64|         for path in charts.values():
>> 65|             assert os.path.exists(path)
   66|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 10. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:87`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
86|         )
>> 87|         assert os.path.exists(excel)
   88|         assert os.path.exists(md)
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 11. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:88`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
87|         assert os.path.exists(excel)
>> 88|         assert os.path.exists(md)
   89|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 12. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:97`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
96|         dep2, loan2 = run_ftp_pricing(sim.deposits, sim.loans, base)
>> 97|         assert dep1["ftp_rate"].sum() == dep2["ftp_rate"].sum()
   98|         assert loan1["ftp_rate"].sum() == loan2["ftp_rate"].sum()
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 13. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:98`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
97|         assert dep1["ftp_rate"].sum() == dep2["ftp_rate"].sum()
>> 98|         assert loan1["ftp_rate"].sum() == loan2["ftp_rate"].sum()
   99|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 14. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/e2e/test_full_pipeline.py:111`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
110|         ).customer_profit
>> 111|         assert high_cost["eva"].sum() < low_cost["eva"].sum()
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 15. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:24`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
23|         curve = build_base_curve()
>> 24|         assert len(curve.tenors) == len(curve.rates) == len(TENORS_YEARS)
   25|         assert curve.scenario == "base"
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 16. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:25`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
24|         assert len(curve.tenors) == len(curve.rates) == len(TENORS_YEARS)
>> 25|         assert curve.scenario == "base"
   26|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 17. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:30`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
29|         curve = build_base_curve()
>> 30|         assert all(a < b for a, b in zip(curve.tenors, curve.tenors[1:]))
   31|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 18. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:36`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
35|         # 0.25 年（3M）对应 2.00%
>> 36|         assert abs(curve.interpolate(0.25) - 0.02) < 1e-9
   37|         # 1.0 年（1Y）对应 2.50%
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 19. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:38`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
37|         # 1.0 年（1Y）对应 2.50%
>> 38|         assert abs(curve.interpolate(1.0) - 0.025) < 1e-9
   39|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 20. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:45`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
44|         mid = curve.interpolate(0.5)
>> 45|         assert abs(mid - 0.022) < 1e-9
   46|         # 0.375 年应在 3M(0.02) 与 6M(0.022) 之间
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 21. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:48`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
47|         between = curve.interpolate(0.375)
>> 48|         assert 0.02 < between < 0.022
   49|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 22. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:54`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
53|         # 低于最短期限 → 取 0D 利率
>> 54|         assert abs(curve.interpolate(0.0) - BASE_RATES[0]) < 1e-9
   55|         # 高于最长期限 → 取 5Y 利率
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 23. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:56`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
55|         # 高于最长期限 → 取 5Y 利率
>> 56|         assert abs(curve.interpolate(30.0) - BASE_RATES[-1]) < 1e-9
   57|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 24. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:63`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
62|         for base_rate, up_rate in zip(curve.rates, up.rates):
>> 63|             assert abs(up_rate - base_rate - 0.005) < 1e-9
   64|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 25. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:70`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
69|         curve.shift(100)
>> 70|         assert curve.rates == original
   71|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 26. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:77`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
76|         down = build_scenario_curve(base, -50)
>> 77|         assert up.scenario == "up"
   78|         assert down.scenario == "down"
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 27. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:78`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
77|         assert up.scenario == "up"
>> 78|         assert down.scenario == "down"
   79|         assert up.rates[0] > base.rates[0]
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 28. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:79`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
78|         assert down.scenario == "down"
>> 79|         assert up.rates[0] > base.rates[0]
   80|         assert down.rates[0] < base.rates[0]
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 29. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:80`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
79|         assert up.rates[0] > base.rates[0]
>> 80|         assert down.rates[0] < base.rates[0]
   81|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 30. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:86`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
85|         rates = [curve.interpolate(t / 10.0) for t in range(0, 51)]
>> 86|         assert all(b >= a for a, b in zip(rates, rates[1:]))
   87|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 31. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:90`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
89|     def test_tenor_years_unit_conversion():
>> 90|         assert abs(tenor_years(6, "months") - 0.5) < 1e-9
   91|         assert abs(tenor_years(365, "days") - 1.0) < 1e-9
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 32. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:91`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
90|         assert abs(tenor_years(6, "months") - 0.5) < 1e-9
>> 91|         assert abs(tenor_years(365, "days") - 1.0) < 1e-9
   92|         assert math.isclose(tenor_years(2.0, "years"), 2.0)
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 33. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_curve_builder.py:92`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
91|         assert abs(tenor_years(365, "days") - 1.0) < 1e-9
>> 92|         assert math.isclose(tenor_years(2.0, "years"), 2.0)
   93|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 34. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:23`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
22|         result = aggregate_customer_profit(dep_ftp, loan_ftp)
>> 23|         assert isinstance(result, CustomerProfitResult)
   24|         assert "eva" in result.customer_profit.columns
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 35. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:24`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
23|         assert isinstance(result, CustomerProfitResult)
>> 24|         assert "eva" in result.customer_profit.columns
   25|         assert "net_income" in result.customer_profit.columns
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 36. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:25`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
24|         assert "eva" in result.customer_profit.columns
>> 25|         assert "net_income" in result.customer_profit.columns
   26|         assert "avg_margin" in result.customer_profit.columns
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 37. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:26`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
25|         assert "net_income" in result.customer_profit.columns
>> 26|         assert "avg_margin" in result.customer_profit.columns
   27|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 38. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:35`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
34|         sample = df.iloc[0]
>> 35|         assert abs(
   36|             sample["net_income"]
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 39. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:47`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
46|         sample = df.iloc[0]
>> 47|         assert abs(sample["eva"] - (sample["net_income"] - sample["capital_cost"])) < 1.0
   48|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 40. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:58`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
57|         expected = sample["loan_principal"] * 0.10 * 0.10
>> 58|         assert abs(sample["capital_cost"] - expected) < 1.0
   59|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 41. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:65`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
64|         result = aggregate_customer_profit(dep_ftp, loan_ftp)
>> 65|         assert result.high_value_customers["eva"].gt(0).all()
   66|         assert result.loss_customers["eva"].lt(0).all()
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 42. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:66`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
65|         assert result.high_value_customers["eva"].gt(0).all()
>> 66|         assert result.loss_customers["eva"].lt(0).all()
   67|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 43. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:73`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
72|         s = result.summary()
>> 73|         assert s["n_high_value"] == len(result.high_value_customers)
   74|         assert s["n_loss"] == len(result.loss_customers)
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 44. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:74`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
73|         assert s["n_high_value"] == len(result.high_value_customers)
>> 74|         assert s["n_loss"] == len(result.loss_customers)
   75|         assert s["n_customers"] == len(result.customer_profit)
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 45. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:75`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
74|         assert s["n_loss"] == len(result.loss_customers)
>> 75|         assert s["n_customers"] == len(result.customer_profit)
   76|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 46. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_customer_profit.py:82`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
81|         result = aggregate_customer_profit(dep_ftp, loan_ftp)
>> 82|         assert result.customer_profit["avg_margin"].between(-0.05, 0.05).all()
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 47. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:33`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
32|         result = generate_ftp_data()
>> 33|         assert isinstance(result, FtpSimulationResult)
   34|         assert len(result.deposits) == 300
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 48. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:34`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
33|         assert isinstance(result, FtpSimulationResult)
>> 34|         assert len(result.deposits) == 300
   35|         assert len(result.loans) == 250
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 49. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:35`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
34|         assert len(result.deposits) == 300
>> 35|         assert len(result.loans) == 250
   36|         assert len(result.customers) == 200
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 50. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:36`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
35|         assert len(result.loans) == 250
>> 36|         assert len(result.customers) == 200
   37|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 51. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:42`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
41|         for col in DEPOSIT_COLS:
>> 42|             assert col in result.deposits.columns, f"缺少字段 {col}"
   43|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 52. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:48`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
47|         for col in LOAN_COLS:
>> 48|             assert col in result.loans.columns, f"缺少字段 {col}"
   49|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 53. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:53`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
52|         result = generate_ftp_data()
>> 53|         assert result.deposits["biz_id"].nunique() == len(result.deposits)
   54|         assert result.loans["biz_id"].nunique() == len(result.loans)
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 54. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:54`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
53|         assert result.deposits["biz_id"].nunique() == len(result.deposits)
>> 54|         assert result.loans["biz_id"].nunique() == len(result.loans)
   55|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 55. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:62`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
61|         loan_cust = set(result.loans["cust_id"])
>> 62|         assert len(deposit_cust & loan_cust) > 0
   63|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 56. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:67`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
66|         result = generate_ftp_data()
>> 67|         assert result.deposits["contract_rate"].between(0.0, 0.08).all()
   68|         assert result.loans["contract_rate"].between(0.01, 0.15).all()
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 57. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:68`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
67|         assert result.deposits["contract_rate"].between(0.0, 0.08).all()
>> 68|         assert result.loans["contract_rate"].between(0.01, 0.15).all()
   69|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 58. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:73`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
72|         result = generate_ftp_data()
>> 73|         assert set(result.deposits["customer_risk_level"].unique()).issubset({1, 2, 3, 4, 5})
   74|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 59. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:79`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
78|         valid = {"活期", "定期3M", "定期6M", "定期1Y", "定期3Y"}
>> 79|         assert set(result.deposits["deposit_type"].unique()).issubset(valid)
   80|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 60. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:85`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
84|         valid = {"流贷", "固贷", "项目贷"}
>> 85|         assert set(result.loans["loan_type"].unique()).issubset(valid)
   86|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 61. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:91`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
90|         r2 = generate_ftp_data(FtpSimulationConfig(seed=42))
>> 91|         assert r1.deposits["principal"].sum() == r2.deposits["principal"].sum()
   92|         assert r1.loans["contract_rate"].sum() == r2.loans["contract_rate"].sum()
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 62. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:92`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
91|         assert r1.deposits["principal"].sum() == r2.deposits["principal"].sum()
>> 92|         assert r1.loans["contract_rate"].sum() == r2.loans["contract_rate"].sum()
   93|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 63. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:97`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
96|         result = generate_ftp_data()
>> 97|         assert (result.deposits["principal"] > 0).all()
   98|         assert (result.loans["principal"] > 0).all()
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 64. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:98`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
97|         assert (result.deposits["principal"] > 0).all()
>> 98|         assert (result.loans["principal"] > 0).all()
   99|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 65. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:104`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
103|         s = result.summary()
>> 104|         assert s["n_deposits"] == len(result.deposits)
   105|         assert s["n_loans"] == len(result.loans)
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 66. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:105`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
104|         assert s["n_deposits"] == len(result.deposits)
>> 105|         assert s["n_loans"] == len(result.loans)
   106|         assert "curve_tenors" in s
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 67. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:106`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
105|         assert s["n_loans"] == len(result.loans)
>> 106|         assert "curve_tenors" in s
   107|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 68. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:113`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
112|         for name in ("customers", "deposits", "loans", "curve"):
>> 113|             assert os.path.exists(paths[name])
   114|         loaded = pd.read_csv(paths["deposits"])
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 69. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_data_generator.py:115`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
114|         loaded = pd.read_csv(paths["deposits"])
>> 115|         assert len(loaded) == 20
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 70. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:22`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
21|         r = price_liability(deposit_row, base_curve)
>> 22|         assert r.side == "liability"
   23|         assert abs(r.margin - (r.ftp_rate - r.contract_rate)) < 1e-12
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 71. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:23`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
22|         assert r.side == "liability"
>> 23|         assert abs(r.margin - (r.ftp_rate - r.contract_rate)) < 1e-12
   24|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 72. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:29`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
28|         r = price_asset(amortizing_loan_row, base_curve)
>> 29|         assert r.side == "asset"
   30|         assert abs(r.margin - (r.contract_rate - r.ftp_rate)) < 1e-12
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 73. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:30`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
29|         assert r.side == "asset"
>> 30|         assert abs(r.margin - (r.contract_rate - r.ftp_rate)) < 1e-12
   31|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 74. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:35`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
34|         r = price_liability(deposit_row, base_curve)
>> 35|         assert r.ftp_rate > 0
   36|         assert r.curve_rate > 0
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 75. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:36`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
35|         assert r.ftp_rate > 0
>> 36|         assert r.curve_rate > 0
   37|         assert r.term_years > 0
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 76. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:37`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
36|         assert r.curve_rate > 0
>> 37|         assert r.term_years > 0
   38|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 77. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:43`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
42|         r = price_liability(deposit_row, base_curve)
>> 43|         assert r.ftp_rate > r.contract_rate
   44|         assert r.margin > 0
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 78. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:44`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
43|         assert r.ftp_rate > r.contract_rate
>> 44|         assert r.margin > 0
   45|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 79. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:50`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
49|         r = price_asset(amortizing_loan_row, base_curve)
>> 50|         assert r.ftp_rate < r.contract_rate
   51|         assert r.margin > 0
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 80. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:51`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
50|         assert r.ftp_rate < r.contract_rate
>> 51|         assert r.margin > 0
   52|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 81. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:57`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
56|         r = price_liability(deposit_row, base_curve, method="match_maturity")
>> 57|         assert abs(r.curve_rate - 0.025) < 1e-9
   58|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 82. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:64`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
63|         cf = price_asset(amortizing_loan_row, base_curve, method="cashflow")
>> 64|         assert cf.curve_rate != mm.curve_rate
   65|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 83. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:71`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
70|         cf = price_liability(deposit_row, base_curve, method="cashflow")
>> 71|         assert abs(cf.curve_rate - mm.curve_rate) < 1e-12
   72|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 84. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:82`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
81|         r_unsec = price_asset(unsecured, base_curve)
>> 82|         assert r_sec.ftp_rate < r_unsec.ftp_rate
   83|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 85. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:91`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
90|         high["customer_risk_level"] = 5
>> 91|         assert price_asset(high, base_curve).ftp_rate > price_asset(low, base_curve).ftp_rate
   92|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 86. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:100`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
99|         for col in ("ftp_rate", "curve_rate", "spread", "margin", "spread_amount", "term_years"):
>> 100|             assert col in dep_ftp.columns
   101|             assert col in loan_ftp.columns
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 87. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:101`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
100|             assert col in dep_ftp.columns
>> 101|             assert col in loan_ftp.columns
   102|         assert len(dep_ftp) == len(ftp_data.deposits)
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 88. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:102`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
101|             assert col in loan_ftp.columns
>> 102|         assert len(dep_ftp) == len(ftp_data.deposits)
   103|         assert len(loan_ftp) == len(ftp_data.loans)
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 89. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:103`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
102|         assert len(dep_ftp) == len(ftp_data.deposits)
>> 103|         assert len(loan_ftp) == len(ftp_data.loans)
   104|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 90. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:109`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
108|         r = price_liability(deposit_row, base_curve)
>> 109|         assert r.spread_amount > 0
   110|         assert abs(r.spread_amount - r.principal * r.margin * r.term_years) < 1e-3
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 91. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_ftp_calc.py:110`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
109|         assert r.spread_amount > 0
>> 110|         assert abs(r.spread_amount - r.principal * r.margin * r.term_years) < 1e-3
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 92. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_report_export.py:31`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
30|         out = export_excel(data, output_path=path)
>> 31|         assert os.path.exists(out)
   32|         assert os.path.getsize(out) > 0
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 93. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_report_export.py:32`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
31|         assert os.path.exists(out)
>> 32|         assert os.path.getsize(out) > 0
   33|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 94. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_report_export.py:39`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
38|         out = export_markdown_report(data, output_path=path)
>> 39|         assert os.path.exists(out)
   40|         with open(out, encoding="utf-8") as f:
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 95. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_report_export.py:42`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
41|             content = f.read()
>> 42|         assert "免责" in content or "教学演示" in content
   43|         assert "高价值客户" in content or "客户盈利" in content
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 96. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_report_export.py:43`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
42|         assert "免责" in content or "教学演示" in content
>> 43|         assert "高价值客户" in content or "客户盈利" in content
   44|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 97. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_report_export.py:60`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
59|             content = f.read()
>> 60|         assert "场景" in content
   61|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 98. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_report_export.py:73`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
72|         for name, path in charts.items():
>> 73|             assert os.path.exists(path), f"图表 {name} 未生成"
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 99. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_scenario.py:30`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
29|         res = simulate_scenario(data, bps=50)
>> 30|         assert isinstance(res, ScenarioResult)
   31|         assert res.scenario == "up"
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 100. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_scenario.py:31`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
30|         assert isinstance(res, ScenarioResult)
>> 31|         assert res.scenario == "up"
   32|         # 升息后曲线利率更高
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 101. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_scenario.py:33`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
32|         # 升息后曲线利率更高
>> 33|         assert res.curve.rates[0] > base_curve.rates[0]
   34|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 102. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_scenario.py:42`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
41|         res = simulate_scenario(data, bps=-50)
>> 42|         assert res.scenario == "down"
   43|         assert res.curve.rates[0] < base_curve.rates[0]
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 103. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_scenario.py:43`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
42|         assert res.scenario == "down"
>> 43|         assert res.curve.rates[0] < base_curve.rates[0]
   44|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 104. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_scenario.py:53`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
52|         if not res.transitions.empty:
>> 53|             assert set(res.transitions["direction"].unique()).issubset(
   54|                 {"盈利→亏损", "亏损→盈利"}
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 105. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_scenario.py:66`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
65|             for _, row in res.transitions.iterrows():
>> 66|                 assert abs(row["scenario_eva"] - row["base_eva"] - row["eva_change"]) < 1.0
   67|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 106. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_scenario.py:77`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
76|         )
>> 77|         assert set(results.keys()) == {"up", "down"}
   78|
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。

### 107. [minor] G.TES.02 使用对应的方法做值断言

- 文件：`testcase/ut/test_scenario.py:87`
- 规则包：python-standards / 引擎：static
- 来源：标准 CodeCheck（Python）
- 说明：建议使用 unittest/pytest 断言方法
- 问题原文：

```
86|         up_loss = int((up.customer_profit["eva"] <= 0).sum())
>> 87|         assert up_loss >= base_loss
```
- 修改建议：写测试用例时使用unittest模块中对应的方法做值断言。
