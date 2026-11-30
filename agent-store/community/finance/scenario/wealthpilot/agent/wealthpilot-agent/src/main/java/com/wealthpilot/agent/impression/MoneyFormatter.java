/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.impression;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;

/**
 * 金额格式化（逐字移植 Python backend/app/api/customers.py 的 _fmt_money）。
 *
 * <p>档位：>=1e8 → X.XX亿；>=1e4 → X.X万；否则千分位整数（f"{v:,.0f}"）。</p>
 *
 * <p>数值运算用 BigDecimal（G.TYP.04），舍入统一 HALF_UP——与原 String.format 行为一致，
 * 测试基线（1,234.56 → "1,235"、9,999.9999万 → "10000.0万"）不受影响。舍入微差备注：
 * Python format 对精确二进制值 round-half-even，Java 为 half-up——仅在恰好 .xx5 平点时
 * 可能差 1（如 2.5 → Python "2" / Java "3"）；金额展示只作为 LLM 事实素材，不影响任何
 * 契约键与前端解析。</p>
 *
 * @since 0.1.0
 */
public final class MoneyFormatter {
    private static final BigDecimal YI = BigDecimal.valueOf(100_000_000L);
    private static final BigDecimal WAN = BigDecimal.valueOf(10_000L);

    private MoneyFormatter() {
    }

    /**
     * Python customers.py _fmt_money 同款三档；Locale.ROOT 固定小数点/千分位符号
     *
     * @param v v
     * @return result
     */
    public static String fmtMoney(double v) {
        BigDecimal amount = BigDecimal.valueOf(v);
        if (amount.compareTo(YI) >= 0) {
            return amount.divide(YI, 2, RoundingMode.HALF_UP).toPlainString() + "亿";
        }
        if (amount.compareTo(WAN) >= 0) {
            return amount.divide(WAN, 1, RoundingMode.HALF_UP).toPlainString() + "万";
        }

        // Python f"{v:,.0f}"：HALF_UP（DecimalFormat 默认 HALF_EVEN，须显式设）；ROOT 分组符。
        // 直接 new DecimalFormat（G.TYP.13：避免对 getNumberInstance 结果做强制下转）
        DecimalFormat grouping = new DecimalFormat("#,##0",
                DecimalFormatSymbols.getInstance(Locale.ROOT));
        grouping.setRoundingMode(RoundingMode.HALF_UP);
        return grouping.format(amount);
    }
}
