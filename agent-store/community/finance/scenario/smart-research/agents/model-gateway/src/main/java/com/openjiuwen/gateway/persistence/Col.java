/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.persistence;

import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * 一列的显式映射描述符：数据库列名 + 实体取值 + 实体回填。
 *
 * <p><b>为什么是 lambda 而不是反射</b>（本类存在的唯一理由）：
 * 交付 jar 要过 ProGuard 混淆，字段名/方法名会被改写。任何靠「属性名反射」的映射
 * ——Hibernate 的隐式列名推导、Spring 的 {@code BeanPropertyRowMapper}——在混淆后<b>必然失效</b>
 * （而且不报错，静默取到 null / 0）。
 * 方法引用（{@code Entity::getAgentId}）在字节码里就是普通的 {@code invokevirtual}，
 * 混淆器会把定义点与调用点<b>一致地</b>改名，因此安全。列名字符串是编译期字面量，不受混淆影响。
 *
 * <p><b>原始类型约定</b>：字段是 {@code int}/{@code long}/{@code boolean}/{@code double} 时，
 * {@code type} 传 {@code int.class}/{@code long.class}/…（Java 里 {@code int.class} 的静态类型就是
 * {@code Class<Integer>}，所以方法引用照样编译得过）；字段是包装类型（可空列）时传 {@code Integer.class}/…。
 * 读取侧据此决定「列值为 NULL 时回 null 还是回零值」——传 {@code int.class} 表示「列 NOT NULL，
 * NULL 归零」，传 {@code Integer.class} 表示「列可空，NULL 保持 null」。
 *
 * @param <T> 实体类型
 * @param <V> 该列的 Java 值类型
 * @since v1.0.0
 */
public final class Col<T, V> {
    /** 数据库列名（字面量，不经反射）。 */
    public final String name;

    /** 值类型；原始类型用 {@code int.class} 之类表示「NOT NULL 列」。 */
    public final Class<V> type;

    /** 实体 → 列值。 */
    public final Function<T, V> get;

    /** 列值 → 实体。 */
    public final BiConsumer<T, V> set;

    /** 写入策略。 */
    public final Role role;

    private Col(String name, Class<V> type, Function<T, V> get, BiConsumer<T, V> set, Role role) {
        this.name = name;
        this.type = type;
        this.get = get;
        this.set = set;
        this.role = role;
    }

    /**
     * 普通列：INSERT 与 UPDATE 都按实体值写（null 也照写）。
     *
     * @param <T>  实体类型。
     * @param <V>  列值类型。
     * @param name 列名。
     * @param type 值类型（原始类型表示 NOT NULL 列）。
     * @param get  实体 → 列值。
     * @param set  列值 → 实体。
     * @return 普通列描述符。
     */
    public static <T, V> Col<T, V> of(String name, Class<V> type, Function<T, V> get, BiConsumer<T, V> set) {
        return new Col<>(name, type, get, set, Role.NORMAL);
    }

    /**
     * {@code created_at} 列（只读创建时间）。
     *
     * @param <T>  实体类型。
     * @param <V>  列值类型。
     * @param name 列名。
     * @param type 值类型。
     * @param get  实体 → 列值。
     * @param set  列值 → 实体。
     * @return 创建时间列描述符。
     */
    public static <T, V> Col<T, V> createdAt(String name, Class<V> type,
                                             Function<T, V> get, BiConsumer<T, V> set) {
        return new Col<>(name, type, get, set, Role.CREATED_AT);
    }

    /**
     * {@code updated_at} 列（JPA {@code @UpdateTimestamp} 语义）。
     *
     * @param <T>  实体类型。
     * @param <V>  列值类型。
     * @param name 列名。
     * @param type 值类型。
     * @param get  实体 → 列值。
     * @param set  列值 → 实体。
     * @return 更新时间列描述符。
     */
    public static <T, V> Col<T, V> updatedAt(String name, Class<V> type,
                                             Function<T, V> get, BiConsumer<T, V> set) {
        return new Col<>(name, type, get, set, Role.UPDATED_AT);
    }

    @Override
    public String toString() {
        return name;
    }

    /** 时间戳列在 INSERT / UPDATE 上的写入策略（复现 JPA 注解语义）。 */
    public enum Role {
        /** 普通列：INSERT 与 UPDATE 都按实体值写（null 也照写）。 */
        NORMAL,
        /**
         * {@code @CreationTimestamp} / 只读创建时间：INSERT 时值非 null 才写（null 让 DDL 的
         * {@code DEFAULT CURRENT_TIMESTAMP} 兜底）；UPDATE 时<b>永不写</b>（等价 {@code updatable=false}）。
         */
        CREATED_AT,
        /**
         * {@code @UpdateTimestamp}：INSERT 时值非 null 才写；UPDATE 时由 {@link JdbcDao} 写入
         * {@code now()} 并回填实体字段——忠实复现注解语义，且不依赖 MySQL 的
         * {@code ON UPDATE CURRENT_TIMESTAMP}（H2 只保证解析该子句，不保证真的触发）。
         */
        UPDATED_AT
    }
}
