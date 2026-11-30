/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.todos;

import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

/**
 * 数据源静态桥（FEAT-069 §3.6/§4.6）——core TodoStorageProvider 经
 * ServiceLoader 无参实例化，DataSource 经本桥由自动装配在数据源建成时
 * 注入；未注入时 create 抛明确异常（fail-fast 指向装配缺失，非 NPE）。
 *
 * <p>生命周期：宿主进程单数据源单次注入；测试场景经 {@link #reset()}
 * 隔离上下文（生产代码不得调用）。</p>
 *
 * @since 0.1.4
 */
public final class DaOwnDataSourceBridge {
    private static final AtomicReference<DataSource> CURRENT = new AtomicReference<>();

    private DaOwnDataSourceBridge() {
    }

    /**
     * 注入数据源（幂等——重复注入以首次为准）。
     *
     * @param dataSource agent 账号读写数据源
     */
    public static void inject(final DataSource dataSource) {
        if (!CURRENT.compareAndSet(null, dataSource) && CURRENT.get() != dataSource) {
            // 双上下文/refresh 场景的环境态重注入——保首例（身份权威不变），
            // WARN 留痕（身份用类名＋identityHashCode，不回显连接信息）
            org.slf4j.LoggerFactory.getLogger(DaOwnDataSourceBridge.class)
                    .warn("duplicate bridge injection ignored: kept={}, rejected={}",
                            CURRENT.get().getClass().getSimpleName() + "@"
                                    + Integer.toHexString(System.identityHashCode(CURRENT.get())),
                            dataSource.getClass().getSimpleName() + "@"
                                    + Integer.toHexString(System.identityHashCode(dataSource)));
        }
    }

    /**
     * 读取注入的数据源。
     *
     * @return 数据源
     * @throws IllegalStateException 未注入（数据面未启用而 todo-storage
     *         配了 da_own_pg——装配面应避免此形态）
     */
    public static DataSource get() {
        DataSource dataSource = CURRENT.get();
        if (dataSource == null) {
            throw new IllegalStateException("DaOwnDataSourceBridge not injected — "
                    + "da_own_pg todo storage requires deepanalyze.data.pg.enabled=true");
        }
        return dataSource;
    }

    /**
     * 注入状态（三段式推导的消费面——配 da_own_pg 且已注入才生效）。
     *
     * @return 已注入为 true
     */
    public static boolean isInjected() {
        return CURRENT.get() != null;
    }

    /**
     * 重置（仅测试隔离用——生产代码不得调用）。
     */
    static void reset() {
        CURRENT.set(null);
    }
}
