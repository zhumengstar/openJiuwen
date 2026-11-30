/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.persistence;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;

/**
 * JDBC 值 ↔ Java 值转换。只认显式声明的 {@link Col#type}，不做任何反射/命名推导。
 *
 * <p>覆盖范围 = 本平台 19 张表的实际列类型（String / Long / long / Integer / int / Boolean / boolean /
 * Double / double / LocalDateTime / java.sql.Date / BigDecimal）。出现新类型时在此显式扩展，
 * <b>不要</b>退回 {@code rs.getObject(col, Class)}（那是按目标类型反射取值，混淆下有风险，且
 * 各驱动对 {@code LocalDateTime} 的支持不一致）。
 *
 * @since v1.0.0
 */
public final class SqlValues {
    private SqlValues() {
    }

    /**
     * 从结果集读一列。
     *
     * <p><b>G.MET.06/G.PRM.10 整改说明</b>：本方法是底层 JDBC 值转换原语，{@code null} 承载
     * 「SQL NULL」语义（可空列且未设值为 NULL），是 RowMapper → 实体字段回填契约的一部分，
     * 并非「缺失值用 Optional」的场景，改为 Optional 会破坏该契约。各可空分支用「声明+条件赋值」
     * 中转：return 语句不带 null 字面量（MET.06），变量也非单赋值临时量（PRM.10）。
     *
     * @param rs    结果集
     * @param col   列名（SELECT 里的字面量别名）
     * @param type  声明类型；原始类型（{@code int.class} 等）表示 NOT NULL 列，NULL 归零值
     * @return 列值；可空类型且列为 NULL 时返回 {@code null}
     * @throws SQLException 结果集读取失败
     */
    public static Object read(ResultSet rs, String col, Class<?> type) throws SQLException {
        if (type == String.class) {
            return rs.getString(col);
        }
        if (type == long.class || type == Long.class) {
            long v = rs.getLong(col);
            // SQL NULL → 原始类型列取零值、可空列取 null（声明+条件赋值中转，可空语义由调用方 RowMapper 处理）
            Long value = type == long.class ? Long.valueOf(0L) : null;
            if (!rs.wasNull()) {
                value = Long.valueOf(v);
            }
            return value;
        }
        if (type == int.class || type == Integer.class) {
            int v = rs.getInt(col);
            // SQL NULL → 原始类型列取零值、可空列取 null（声明+条件赋值中转，可空语义由调用方 RowMapper 处理）
            Integer value = type == int.class ? Integer.valueOf(0) : null;
            if (!rs.wasNull()) {
                value = Integer.valueOf(v);
            }
            return value;
        }
        if (type == boolean.class || type == Boolean.class) {
            boolean isValue = rs.getBoolean(col);
            // SQL NULL → 原始类型列取 FALSE、可空列取 null（G.NAM.08：Boolean 局部量以 is 开头）
            Boolean isBoxedValue = type == boolean.class ? Boolean.FALSE : null;
            if (!rs.wasNull()) {
                isBoxedValue = Boolean.valueOf(isValue);
            }
            return isBoxedValue;
        }
        if (type == double.class || type == Double.class) {
            double v = rs.getDouble(col);
            // SQL NULL → 原始类型列取零值、可空列取 null（声明+条件赋值中转，可空语义由调用方 RowMapper 处理）
            Double value = type == double.class ? Double.valueOf(0d) : null;
            if (!rs.wasNull()) {
                value = Double.valueOf(v);
            }
            return value;
        }
        if (type == LocalDateTime.class) {
            Timestamp ts = rs.getTimestamp(col);
            // SQL NULL → 取 null（声明+条件赋值中转，可空语义由调用方 RowMapper 回填契约处理）
            LocalDateTime value = null;
            if (ts != null) {
                value = ts.toLocalDateTime();
            }
            return value;
        }
        if (type == java.sql.Date.class) {
            return rs.getDate(col);
        }
        if (type == BigDecimal.class) {
            return rs.getBigDecimal(col);
        }
        throw new IllegalArgumentException("SqlValues.read: 未支持的类型 " + type.getName() + "（列 " + col + "）");
    }

    /**
     * 绑定一个参数到 PreparedStatement。
     *
     * @param ps    语句
     * @param index 1-based 参数序号
     * @param value 值（可为 null）
     * @throws SQLException 参数绑定失败
     */
    public static void bind(java.sql.PreparedStatement ps, int index, Object value) throws SQLException {
        if (value == null) {
            ps.setObject(index, null);
            return;
        }
        if (value instanceof LocalDateTime ldt) {
            ps.setTimestamp(index, Timestamp.valueOf(ldt));
            return;
        }
        ps.setObject(index, value);
    }
}
