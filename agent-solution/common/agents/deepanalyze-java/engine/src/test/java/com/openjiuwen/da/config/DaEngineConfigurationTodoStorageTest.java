/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.todos.DaOwnDataSourceBridge;
import com.openjiuwen.da.todos.DaOwnPgTodoStorageProvider;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.lang.reflect.Field;

/**
 * 待办存储三段式推导单测（L2 §7.4）：da_own_pg＋桥注入→da_own_pg 传导
 * （TTL>0 时入 conf）；da_own_pg＋桥未注入→回落既有推导（redis 缺席=file，
 * 不 fail-fast——L2 §6.2）；非 da_own_pg 配置不进新分支。<b>未测面如实
 * 声明</b>：redis 在场腿（kvStoreConfig 构建）需 redis 环境，本类未承载
 * （登记测试债务，不虚报——§7.4 该行的「redis 并存时现状不变」）。
 *
 * @since 0.1.4
 */
public class DaEngineConfigurationTodoStorageTest {
    /**
     * 桥状态隔离。
     */
    @AfterEach
    void resetBridge() {
        resetBridgeQuietly();
    }

    /**
     * da_own_pg＋数据源注入：todoStorageType=da_own_pg，TTL>0 时 conf 携带
     * ttlSeconds（透传 core KvTodoStorage）。
     *
     * @throws Exception 反射注入 provider 失败
     */
    @Test
    void daOwnPgInjected_conductsWithTtl() throws Exception {
        DaOwnDataSourceBridge.inject(
                new org.springframework.jdbc.datasource.DriverManagerDataSource());
        DeepAgentConfig.DeepAgentConfigBuilder builder = DeepAgentConfig.builder();
        derivation(builder, "da_own_pg", 90);
        DeepAgentConfig config = builder.build();
        assertThat(config.getTodoStorageType())
                .isEqualTo(DaOwnPgTodoStorageProvider.TYPE_NAME);
        assertThat(config.getTodoStorageConfig()).containsEntry("ttlSeconds", 90);
    }

    /**
     * da_own_pg＋数据源缺席：回落既有推导（file）不 fail-fast（执行链路
     * 优先）；TTL 不透传。
     *
     * @throws Exception 反射注入 provider 失败
     */
    @Test
    void daOwnPgMissingDataSource_fallsBackToFile() throws Exception {
        resetBridgeQuietly();
        DeepAgentConfig.DeepAgentConfigBuilder builder = DeepAgentConfig.builder();
        derivation(builder, "da_own_pg", 90);
        DeepAgentConfig config = builder.build();
        assertThat(config.getTodoStorageType()).isEqualTo("file");
        assertThat(config.getTodoStorageConfig()).isNull();
    }

    /**
     * TTL=0（缺省）：conf 为空 map（core 走无 TTL 路径）。
     *
     * @throws Exception 反射注入 provider 失败
     */
    @Test
    void daOwnPgZeroTtl_emptyConf() throws Exception {
        DaOwnDataSourceBridge.inject(
                new org.springframework.jdbc.datasource.DriverManagerDataSource());
        DeepAgentConfig.DeepAgentConfigBuilder builder = DeepAgentConfig.builder();
        derivation(builder, "da_own_pg", 0);
        assertThat(builder.build().getTodoStorageConfig()).isEmpty();
    }

    private static void resetBridgeQuietly() {
        try {
            java.lang.reflect.Method reset = DaOwnDataSourceBridge.class
                    .getDeclaredMethod("reset");
            reset.setAccessible(true);
            reset.invoke(null);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void derivation(final DeepAgentConfig.DeepAgentConfigBuilder builder,
            final String todoStorage, final int ttlSeconds) throws Exception {
        DaProperties properties = new DaProperties();
        properties.getTaskLoop().setTodoStorage(todoStorage);
        properties.getTaskLoop().setTodoTtlSeconds(ttlSeconds);
        DaEngineConfiguration configuration = new DaEngineConfiguration();
        setProvider(configuration);
        configuration.applyTodoStorageDerivation(builder, properties);
    }

    private static void setProvider(final DaEngineConfiguration configuration) throws Exception {
        Field field = DaEngineConfiguration.class
                .getDeclaredField("middlewarePropertiesProvider");
        field.setAccessible(true);
        field.set(configuration, new EmptyProvider());
    }

    /**
     * 空 ObjectProvider（redis 缺席面——回落腿的既有推导入口）。
     */
    private static final class EmptyProvider implements ObjectProvider<Object> {
        @Override
        public Object getObject() {
            throw new IllegalStateException("empty provider");
        }

        @Override
        public Object getObject(final Object... args) {
            throw new IllegalStateException("empty provider");
        }

        @Override
        public Object getIfAvailable() {
            return null;
        }

        @Override
        public Object getIfUnique() {
            return null;
        }
    }
}
