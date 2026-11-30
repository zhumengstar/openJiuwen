/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.impression;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CustomerFactCompressor 单测（计划 Phase 4）：事实行 / 前 5 大排序与占比 /
 * fmtMoney 边界（1e8、1e4、千分位）/ 无持仓 / assetInfo 拼接——逐项对照
 * Python backend/app/api/customers.py _impression_user_prompt 与 _fmt_money。
 */
class CustomerFactCompressorTest {
    private final CustomerFactCompressor compressor = new CustomerFactCompressor();

    // ---------- 完整事实行（精确全文比对） ----------

    @Test
    void compressRendersFactLinesHeldAndMatured() {
        Map<String, Object> customer = new LinkedHashMap<>();
        customer.put("CUST_NAME", "客户A");
        customer.put("AGE", 45);
        customer.put("occupation", "企业主");
        customer.put("CUST_LVL_CD_label", "私行客户");
        customer.put("CUSTM_RSK_LVL_CD", 3);
        customer.put("NTV_PLC", "示例市");
        customer.put("OPN_ACC_DT", "2018-03-15 00:00:00"); // Python [:10] → 截前 10 字符

        Map<String, Object> full = new LinkedHashMap<>();
        full.put("customer", customer);
        full.put("heldProducts", List.of(
                product("产品A", 500_000),
                product("产品B", 100_000)));
        full.put("maturedProducts", List.of(
                matured(500_000),
                matured(250_000.5)));

        // 总市值 60 万；占比 500000/600000=83.33→83、100000/600000=16.67→17（%.0f）
        // 到期合计 750000.5 → 75.0万
        String expected = """
                【客户信息】
                姓名：客户A
                年龄：45
                职业：企业主
                客户等级：私行客户
                风险承受等级：R3（1低-5高）
                常住地：示例市
                开户日期：2018-03-15
                在持产品：2只，持仓总市值：60.0万元
                  - 产品A：50.0万元，占83%
                  - 产品B：10.0万元，占17%
                已到期产品：2只，累计到期金额：75.0万元

                请现在为我生成客户初印象总结。""";
        assertThat(compressor.compress(full)).isEqualTo(expected);
    }

    // ---------- 回落链（Python or / .get(k, default) 语义） ----------

    @Test
    void compressAppliesPythonFallbacks() {
        Map<String, Object> customer = new LinkedHashMap<>();
        customer.put("occupation", "");                    // 空串 falsy → 未知
        customer.put("CUST_LVL_CD", "C3");                 // 无 label → 回落 CUST_LVL_CD
        customer.put("CUSTM_RSK_LVL_CD", null);            // null → R?
        customer.put("OPN_ACC_DT", "2020-01-02");          // 短于 10 字符原样

        Map<String, Object> full = new LinkedHashMap<>();
        full.put("customer", customer);

        String out = compressor.compress(full);
        assertThat(out)
                .contains("姓名：未知")                      // CUST_NAME 缺失
                .contains("年龄：未知")                      // AGE 缺失
                .contains("职业：未知")
                .contains("客户等级：C3")
                .contains("风险承受等级：R?（1低-5高）")
                .contains("常住地：未知")
                .contains("开户日期：2020-01-02")
                .contains("在持产品：无");                   // heldProducts 缺失 → 无
        assertThat(out).doesNotContain("已到期产品");        // maturedProducts 缺失 → 不渲染该行
    }

    // ---------- 前 5 大持仓：排序键只看 BAL、名称回落、current_value 只进总市值 ----------

    @Test
    void compressSortsTop5ByBalDescendingWithShareAndNameFallback() {
        List<Map<String, Object>> held = new ArrayList<>();
        held.add(product("低额产品", 2_000));                 // 第 6 名 → 被 [:5] 截掉
        Map<String, Object> noBal = new LinkedHashMap<>();   // 只有 current_value：进总市值、排序按 BAL=0 垫底
        noBal.put("prd_nm", "估值产品");
        noBal.put("current_value", 200_000);
        held.add(noBal);
        held.add(product("丁产品", 40_000));
        Map<String, Object> nameFallback = new LinkedHashMap<>(); // 无 prd_nm → 回落 product_name
        nameFallback.put("product_name", "乙产品");
        nameFallback.put("BAL", 300_000);
        held.add(nameFallback);
        held.add(product("丙产品", 150_000));
        held.add(product("甲产品", 500_000));

        Map<String, Object> full = new LinkedHashMap<>();
        full.put("heldProducts", held);

        String out = compressor.compress(full);

        // 总市值 = 2000+200000+40000+300000+150000+500000 = 1,192,000 → 119.2万
        assertThat(out).contains("在持产品：6只，持仓总市值：119.2万元");
        List<String> topLines = out.lines().filter(l -> l.startsWith("  - ")).toList();

        // BAL 降序前 5：甲 500000(42%)、乙 300000(25%)、丙 150000(13%)、丁 40000(3%)、低额 2000(0%)；
        // 估值产品 BAL=0 排第 6 被截掉（current_value 不参与排序——Python 同款）
        assertThat(topLines).containsExactly(
                "  - 甲产品：50.0万元，占42%",
                "  - 乙产品：30.0万元，占25%",
                "  - 丙产品：15.0万元，占13%",
                "  - 丁产品：4.0万元，占3%",
                "  - 低额产品：2,000元，占0%");
    }

    @Test
    void compressOmitsShareWhenTotalIsZero() {
        // 全部 BAL=0 → total=0 → pct 为空串（Python: if total > 0 else ""）
        Map<String, Object> full = new LinkedHashMap<>();
        full.put("heldProducts", List.of(product("零持仓产品", 0)));

        String out = compressor.compress(full);
        assertThat(out).contains("在持产品：1只，持仓总市值：0元");
        assertThat(out).contains("  - 零持仓产品：0元");
        assertThat(out).doesNotContain("占");
    }

    // ---------- assetInfo 拼接（Python: v is not None 才进，空串保留） ----------

    @Test
    void compressJoinsNonNullAssetInfoEntries() {
        Map<String, Object> assetInfo = new LinkedHashMap<>();
        assetInfo.put("total_assets", 1_234_567.89);
        assetInfo.put("risk_level", "R3");
        assetInfo.put("null_field", null);      // None → 跳过
        assetInfo.put("empty_field", "");       // 空串保留（Python 只滤 None）

        Map<String, Object> full = new LinkedHashMap<>();
        full.put("assetInfo", assetInfo);

        assertThat(compressor.compress(full))
                .contains("资产信息：total_assets=1234567.89，risk_level=R3，empty_field=");
    }

    @Test
    void compressSkipsAssetInfoLineWhenAllNullorNotMap() {
        Map<String, Object> allNull = new LinkedHashMap<>();
        allNull.put("a", null);
        Map<String, Object> full1 = new LinkedHashMap<>();
        full1.put("assetInfo", allNull);
        assertThat(compressor.compress(full1)).doesNotContain("资产信息");

        Map<String, Object> full2 = new LinkedHashMap<>();
        full2.put("assetInfo", "not-a-map");   // 非 dict → 整段跳过（Python isinstance 检查）
        assertThat(compressor.compress(full2)).doesNotContain("资产信息");
    }

    // ---------- MoneyFormatter（Python _fmt_money 边界） ----------

    @Test
    void fmtMoneyCoversAllThreeTiers() {
        assertThat(MoneyFormatter.fmtMoney(100_000_000)).isEqualTo("1.00亿");   // >=1e8 → X.XX亿
        assertThat(MoneyFormatter.fmtMoney(152_300_000)).isEqualTo("1.52亿");
        assertThat(MoneyFormatter.fmtMoney(99_999_999)).isEqualTo("10000.0万"); // 1e8 下沿仍走万档
        assertThat(MoneyFormatter.fmtMoney(10_000)).isEqualTo("1.0万");         // >=1e4 → X.X万
        assertThat(MoneyFormatter.fmtMoney(12_345)).isEqualTo("1.2万");
        assertThat(MoneyFormatter.fmtMoney(9_999)).isEqualTo("9,999");          // 否则千分位整数
        assertThat(MoneyFormatter.fmtMoney(1_234.56)).isEqualTo("1,235");
        assertThat(MoneyFormatter.fmtMoney(999)).isEqualTo("999");
        assertThat(MoneyFormatter.fmtMoney(0)).isEqualTo("0");
    }

    // ---------- fixtures ----------

    private static Map<String, Object> product(String name, double bal) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("prd_nm", name);
        p.put("BAL", bal);
        return p;
    }

    private static Map<String, Object> matured(double dueAmt) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("DUE_AMT", dueAmt);
        return p;
    }
}
