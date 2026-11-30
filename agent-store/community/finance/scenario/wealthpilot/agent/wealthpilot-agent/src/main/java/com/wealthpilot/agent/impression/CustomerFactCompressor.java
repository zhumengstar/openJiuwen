/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.impression;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;

/**
 * 客户 /full 画像 → 事实清单压缩（逐字移植 Python backend/app/api/customers.py 的
 * _impression_user_prompt——模型只做总结，不编造）。
 *
 * <p>移植约定：</p>
 * <ul>
 * <li>Python {@code a or b} 的 falsy 回落（None/""/0/false/空集合/空 dict）→
 * {@link #falsy(Object)} 判定 + {@link #or(Object, Object)} / {@link #orDefault(Object, String)}；</li>
 * <li>Python {@code c.get(k, '未知')} 仅在键缺失时回落；JSON 显式 null 时 Python 会渲染
 * "None"（数据缺陷伪影），Java 统一按「未知」处理（{@link #getOrUnknown}）；</li>
 * <li>Python {@code float(x)} → {@link #toMoney(Object)}：Number/数字字符串转 double，
 * 坏字符串抛 NumberFormatException（与 Python float() ValueError 等效，
 * 被 ImpressionService 折叠为「初印象生成失败」error 帧）；</li>
 * <li>非 dict 的产品元素跳过（Python 会 AttributeError → error 帧；真实 MCP 数据均为 dict，
 * 跳过不改变合法数据的输出）。</li>
 * </ul>
 *
 * @since 0.1.0
 */
@Component
public class CustomerFactCompressor {
    /**
     * Python _impression_user_prompt(full)：返回【客户信息】事实清单 + 生成指令尾句
     *
     * @param full full
     * @return result
     */
    public String compress(Map<String, Object> full) {
        Map<String, Object> safeFull = full == null ? Map.of() : full;
        Map<?, ?> c = asMap(safeFull.get("customer"));            // Python: full.get("customer") or {}
        List<Map<?, ?>> held = asMapList(safeFull.get("heldProducts"));   // or []
        List<Map<?, ?>> matured = asMapList(safeFull.get("maturedProducts"));

        List<String> lines = new ArrayList<>();
        lines.add("姓名：" + getOrUnknown(c, "CUST_NAME"));
        lines.add("年龄：" + getOrUnknown(c, "AGE"));
        lines.add("职业：" + orDefault(c.get("occupation"), "未知"));
        lines.add("客户等级：" + orDefault(or(c.get("CUST_LVL_CD_label"), c.get("CUST_LVL_CD")).orElse(null), "未知"));
        lines.add("风险承受等级：R" + orDefault(c.get("CUSTM_RSK_LVL_CD"), "?") + "（1低-5高）");
        lines.add("常住地：" + orDefault(c.get("NTV_PLC"), "未知"));

        // Python: str(c.get('OPN_ACC_DT') or '未知')[:10]
        String openDate = orDefault(c.get("OPN_ACC_DT"), "未知");
        lines.add("开户日期：" + (openDate.length() > 10 ? openDate.substring(0, 10) : openDate));

        if (!held.isEmpty()) {
            // Python: total = sum(float(p.get("BAL") or p.get("current_value") or 0) for p in held)
            double total = 0;
            for (Map<?, ?> p : held) {
                total += toMoney(or(p.get("BAL"), p.get("current_value")).orElse(null));
            }
            lines.add("在持产品：" + held.size() + "只，持仓总市值：" + MoneyFormatter.fmtMoney(total) + "元");

            // Python: sorted(held, key=lambda x: -float(x.get("BAL") or 0))[:5]
            //（排序键只看 BAL，不回落 current_value；List.sort 稳定排序 = Python sorted 平手保持原序）
            List<Map<?, ?>> top = new ArrayList<>(held);
            top.sort(Comparator.comparingDouble((Map<?, ?> p) -> toMoney(p.get("BAL"))).reversed());
            for (Map<?, ?> p : top.subList(0, Math.min(5, top.size()))) {
                String name = orDefault(or(p.get("prd_nm"), p.get("product_name")).orElse(null), "未知产品");
                double bal = toMoney(p.get("BAL"));

                // Python: pct = f"，占{bal / total * 100:.0f}%" if total > 0 else ""
                // G.TYP.04：百分比走 BigDecimal（HALF_UP 对齐原 %.0f 行为）
                String pct = total > 0
                        ? "，占" + BigDecimal.valueOf(bal)
                                .multiply(BigDecimal.valueOf(100))
                                .divide(BigDecimal.valueOf(total), 0, RoundingMode.HALF_UP)
                                .toPlainString() + "%"
                        : "";
                lines.add("  - " + name + "：" + MoneyFormatter.fmtMoney(bal) + "元" + pct);
            }
        } else {
            lines.add("在持产品：无");
        }

        if (!matured.isEmpty()) {
            // Python: due_total = sum(float(p.get("DUE_AMT") or 0) for p in matured)
            double dueTotal = 0;
            for (Map<?, ?> p : matured) {
                dueTotal += toMoney(p.get("DUE_AMT"));
            }
            lines.add("已到期产品：" + matured.size() + "只，累计到期金额：" + MoneyFormatter.fmtMoney(dueTotal) + "元");
        }

        // Python: asset = full.get("assetInfo"); isinstance(asset, dict) and asset →
        //         "，".join(f"{k}={v}" for k, v in asset.items() if v is not None)
        //（只滤 None：空串/0 保留，与 Python `v is not None` 一致）
        if (safeFull.get("assetInfo") instanceof Map<?, ?> assetMap && !assetMap.isEmpty()) {
            StringJoiner joiner = new StringJoiner("，");
            assetMap.forEach((k, v) -> {
                if (v != null) {
                    joiner.add(k + "=" + v);
                }
            });
            if (joiner.length() > 0) {
                lines.add("资产信息：" + joiner);
            }
        }

        return "【客户信息】\n" + String.join("\n", lines) + "\n\n请现在为我生成客户初印象总结。";
    }

    // ---------- Python 语义 helpers ----------

    /**
     * Python truthy：None/""/0/0.0/False/空集合/空 dict → falsy（`a or b` 回落语义）
     *
     * @param v 待判定值
     * @return 是否 falsy
     */
    static boolean falsy(Object v) {
        if (v == null) {
            return true;
        }
        if (v instanceof String s) {
            return s.isEmpty();
        }
        if (v instanceof Number n) {
            return n.doubleValue() == 0;
        }
        if (v instanceof Boolean b) {
            return !b;
        }
        if (v instanceof Collection<?> col) {
            return col.isEmpty();
        }
        if (v instanceof Map<?, ?> m) {
            return m.isEmpty();
        }
        return false;
    }

    /**
     * Python `a or b`：返回第一个 truthy 值；全 falsy → Optional.empty()
     *
     * @param a 左值
     * @param b 右值
     * @return 第一个 truthy 值
     */
    static Optional<Object> or(Object a, Object b) {
        if (!falsy(a)) {
            return Optional.of(a);
        }
        return falsy(b) ? Optional.empty() : Optional.of(b);
    }

    /**
     * Python f"{v or fallback}"
     *
     * @param v 原值
     * @param fallback 回落值
     * @return 字符串
     */
    static String orDefault(Object v, String fallback) {
        return falsy(v) ? fallback : String.valueOf(v);
    }

    /**
     * Python c.get(key, '未知')：键缺失或值为 null 都回落（见类注释的 null 渲染差异说明）
     *
     * @param map 源 map
     * @param key 键
     * @return 值或「未知」
     */
    static String getOrUnknown(Map<?, ?> map, String key) {
        Object v = map.get(key);
        return v == null ? "未知" : String.valueOf(v);
    }

    /**
     * Python float(x or 0)：falsy→0；Number→doubleValue；数字字符串→解析；坏字符串抛异常（等效 float() ValueError）
     *
     * @param v 原值
     * @return 金额
     */
    static double toMoney(Object v) {
        if (falsy(v)) {
            return 0;
        }
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        return Double.parseDouble(String.valueOf(v).strip());
    }

    /**
     * Python: full.get("customer") or {}
     *
     * @param v 原值
     * @return map 或空 map
     */
    static Map<?, ?> asMap(Object v) {
        return v instanceof Map<?, ?> m ? m : Map.of();
    }

    /**
     * Python: full.get("heldProducts") or []；元素只保留 dict（见类注释）
     *
     * @param v 原值
     * @return map 列表
     */
    static List<Map<?, ?>> asMapList(Object v) {
        if (!(v instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<Map<?, ?>> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                result.add(m);
            }
        }
        return result;
    }
}
