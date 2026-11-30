/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 共享数据面配置（deepanalyze.data.*）：DA 侧共享 PostgreSQL 与媒体文件目录。
 *
 * @since 0.1.1
 */
@ConfigurationProperties(prefix = "deepanalyze.data")
public class DaDataProperties {
    /** 共享 PG 连接配置。 */
    private final Pg pg = new Pg();

    /** DA 数据目录（媒体 meta.json 所在的共享卷挂点；空表示媒体数据面未配置）。 */
    private String mediaDir = "";

    /**
     * 读取 PG 配置。
     *
     * @return PG 配置
     */
    public Pg getPg() {
        return pg;
    }

    /**
     * 读取媒体目录。
     *
     * @return 目录
     */
    public String getMediaDir() {
        return mediaDir;
    }

    /**
     * 设置媒体目录。
     *
     * @param mediaDir 目录
     */
    public void setMediaDir(String mediaDir) {
        this.mediaDir = mediaDir;
    }

    /**
     * 共享 PostgreSQL 连接配置（只读数据面；宿主不写 messages/sessions）。
     *
     * @since 0.1.1
     */
    public static class Pg {
        /** 数据面开关；true 时 jdbcUrl 必填（fail-fast）。 */
        private boolean enabled;

        /** JDBC URL（如 jdbc:postgresql://host:5432/deepanalyze）。 */
        private String jdbcUrl = "";

        /** 用户名。 */
        private String username = "";

        /** 密码（经配置面注入，禁止硬编码）。 */
        private String password = "";

        /** 单查询超时（毫秒）。 */
        private int queryTimeoutMs = 5_000;

        /**
         * 读取开关。
         *
         * @return 开关值
         */
        public boolean isEnabled() {
            return enabled;
        }

        /**
         * 设置开关。
         *
         * @param enabled 开关值
         */
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /**
         * 读取 JDBC URL。
         *
         * @return URL
         */
        public String getJdbcUrl() {
            return jdbcUrl;
        }

        /**
         * 设置 JDBC URL。
         *
         * @param jdbcUrl URL
         */
        public void setJdbcUrl(String jdbcUrl) {
            this.jdbcUrl = jdbcUrl;
        }

        /**
         * 读取用户名。
         *
         * @return 用户名
         */
        public String getUsername() {
            return username;
        }

        /**
         * 设置用户名。
         *
         * @param username 用户名
         */
        public void setUsername(String username) {
            this.username = username;
        }

        /**
         * 读取密码。
         *
         * @return 密码
         */
        public String getPassword() {
            return password;
        }

        /**
         * 设置密码。
         *
         * @param password 密码
         */
        public void setPassword(String password) {
            this.password = password;
        }

        /**
         * 读取查询超时。
         *
         * @return 毫秒
         */
        public int getQueryTimeoutMs() {
            return queryTimeoutMs;
        }

        /**
         * 设置查询超时。
         *
         * @param queryTimeoutMs 毫秒
         */
        public void setQueryTimeoutMs(int queryTimeoutMs) {
            this.queryTimeoutMs = queryTimeoutMs;
        }
    }
}
