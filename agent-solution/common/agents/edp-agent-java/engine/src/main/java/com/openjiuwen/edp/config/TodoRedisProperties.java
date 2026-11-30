/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * Redis 业务配置属性（FEAT-053 后缩减为业务键载体）。
 *
 * <p>对应配置前缀 {@code deep-agent.redis}。连接类字段已废止（不做兼容读取）：
 * 残留由 {@link EdpaLegacyRedisConfigGuard} 在装配期拦截并输出迁移指引，统一连接参数
 * 迁移到 {@code openjiuwen.service.middleware.redis.<ref>.*}。本类仅保留
 * {@code checkpointer-ttl-minutes} 业务语义键（会话断点恢复 TTL）。</p>
 *
 * @since 2024-01-01
 */
@ConfigurationProperties(prefix = "deep-agent.redis")
public class TodoRedisProperties {
    /**
     * 部署模式：single | sentinel | cluster。
     *
     * @deprecated FEAT-053：连接类键已废止，迁移到 {@code openjiuwen.service.middleware.redis.<ref>.type}
     *             （single→standalone、cluster→cluster；sentinel 本版本不支持），残留将导致启动失败。
     */
    @Deprecated
    private String mode = "single";

    /**
     * 单机模式主机。
     *
     * @deprecated FEAT-053：连接类键已废止，迁移到 {@code openjiuwen.service.middleware.redis.<ref>.host}，
     *             残留将导致启动失败。
     */
    @Deprecated
    private String host = "localhost";

    /**
     * 单机模式端口。
     *
     * @deprecated FEAT-053：连接类键已废止，迁移到 {@code openjiuwen.service.middleware.redis.<ref>.port}，
     *             残留将导致启动失败。
     */
    @Deprecated
    private int port = 6379;

    /**
     * 认证密码（环境变量 EDPA_REDIS_PASSWORD 注入）。
     *
     * @deprecated FEAT-053：连接类键已废止，迁移到 {@code openjiuwen.service.middleware.redis.<ref>
     *             .encrypted-password}（统一密文口令），残留将导致启动失败。
     */
    @Deprecated
    private String password;

    /**
     * 数据库索引。
     *
     * @deprecated FEAT-053：连接类键已废止，迁移到 {@code openjiuwen.service.middleware.redis.<ref>.database}，
     *             残留将导致启动失败。
     */
    @Deprecated
    private int database = 0;

    /**
     * 连接建立超时（毫秒）。
     *
     * @deprecated FEAT-053：连接类键已废止，迁移到 {@code openjiuwen.service.middleware.redis.<ref>.timeout-ms}
     *             （统一收口为单一超时），残留将导致启动失败。
     */
    @Deprecated
    private int connectTimeoutMs = 5000;

    /**
     * Socket 读写超时（毫秒）。
     *
     * @deprecated FEAT-053：连接类键已废止，迁移到 {@code openjiuwen.service.middleware.redis.<ref>.timeout-ms}
     *             （统一收口为单一超时），残留将导致启动失败。
     */
    @Deprecated
    private int socketTimeoutMs = 10000;

    /**
     * 哨兵模式配置。
     *
     * @deprecated FEAT-053：连接类键已废止，sentinel 拓扑本版本不支持（统一中间件无对应配置），
     *             残留将导致启动失败。
     */
    @Deprecated
    private SentinelConfig sentinel = new SentinelConfig();

    /**
     * 集群模式配置。
     *
     * @deprecated FEAT-053：连接类键已废止，迁移到 {@code openjiuwen.service.middleware.redis.<ref>}
     *             （type=cluster + nodes 列表；max-redirects 无对应键），残留将导致启动失败。
     */
    @Deprecated
    private ClusterConfig cluster = new ClusterConfig();

    /**
     * Checkpointer TTL（分钟），UC-18。
     */
    private int checkpointerTtlMinutes = 60;

    /**
     * Gets the mode.
     *
     * @return the result
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public String getMode() {
        return mode;
    }

    /**
     * Sets the mode.
     *
     * @param mode the mode value
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public void setMode(String mode) {
        this.mode = mode;
    }

    /**
     * Gets the host.
     *
     * @return the result
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public String getHost() {
        return host;
    }

    /**
     * Sets the host.
     *
     * @param host the host value
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public void setHost(String host) {
        this.host = host;
    }

    /**
     * Gets the port.
     *
     * @return the result
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public int getPort() {
        return port;
    }

    /**
     * Sets the port.
     *
     * @param port the port value
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public void setPort(int port) {
        this.port = port;
    }

    /**
     * Gets the password.
     *
     * @return the result
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public String getPassword() {
        return password;
    }

    /**
     * Sets the password.
     *
     * @param password the password value
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public void setPassword(String password) {
        this.password = password;
    }

    /**
     * Gets the database.
     *
     * @return the result
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public int getDatabase() {
        return database;
    }

    /**
     * Sets the database.
     *
     * @param database the database value
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public void setDatabase(int database) {
        this.database = database;
    }

    /**
     * Gets the connect timeout ms.
     *
     * @return the result
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    /**
     * Sets the connect timeout ms.
     *
     * @param connectTimeoutMs the connectTimeoutMs value
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    /**
     * Gets the socket timeout ms.
     *
     * @return the result
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public int getSocketTimeoutMs() {
        return socketTimeoutMs;
    }

    /**
     * Sets the socket timeout ms.
     *
     * @param socketTimeoutMs the socketTimeoutMs value
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public void setSocketTimeoutMs(int socketTimeoutMs) {
        this.socketTimeoutMs = socketTimeoutMs;
    }

    /**
     * Gets the sentinel.
     *
     * @return the result
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public SentinelConfig getSentinel() {
        return sentinel;
    }

    /**
     * Sets the sentinel.
     *
     * @param sentinel the sentinel value
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public void setSentinel(SentinelConfig sentinel) {
        this.sentinel = sentinel;
    }

    /**
     * Gets the cluster.
     *
     * @return the result
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public ClusterConfig getCluster() {
        return cluster;
    }

    /**
     * Sets the cluster.
     *
     * @param cluster the cluster value
     * @deprecated FEAT-053：连接类键已废止（见字段级说明）。
     */
    @Deprecated
    public void setCluster(ClusterConfig cluster) {
        this.cluster = cluster;
    }

    /**
     * Gets the checkpointer ttl minutes.
     *
     * @return the result
     */
    public int getCheckpointerTtlMinutes() {
        return checkpointerTtlMinutes;
    }

    /**
     * Sets the checkpointer ttl minutes.
     *
     * @param checkpointerTtlMinutes the checkpointerTtlMinutes value
     */
    public void setCheckpointerTtlMinutes(int checkpointerTtlMinutes) {
        this.checkpointerTtlMinutes = checkpointerTtlMinutes;
    }

    /**
     * 哨兵模式配置。
     *
     * @deprecated FEAT-053：连接类配置已废止，sentinel 拓扑本版本不支持，残留将导致启动失败。
     */
    @Deprecated
    public static class SentinelConfig {
        /**
         * 主节点名（如 mymaster）。
         */
        private String master;

        /**
         * 哨兵节点列表（host:port）。
         */
        private List<String> nodes = new ArrayList<>();

        /**
         * 哨兵认证密码。
         */
        private String password;

        /**
         * Gets the master.
         *
         * @return the result
         */
        public String getMaster() {
            return master;
        }

        /**
         * Sets the master.
         *
         * @param master the master value
         */
        public void setMaster(String master) {
            this.master = master;
        }

        /**
         * Gets the nodes.
         *
         * @return the result
         */
        public List<String> getNodes() {
            return nodes;
        }

        /**
         * Sets the nodes.
         *
         * @param nodes the nodes value
         */
        public void setNodes(List<String> nodes) {
            this.nodes = nodes;
        }

        /**
         * Gets the password.
         *
         * @return the result
         */
        public String getPassword() {
            return password;
        }

        /**
         * Sets the password.
         *
         * @param password the password value
         */
        public void setPassword(String password) {
            this.password = password;
        }
    }

    /**
     * 集群模式配置。
     *
     * @deprecated FEAT-053：连接类配置已废止，迁移到 {@code openjiuwen.service.middleware.redis.<ref>}
     *             （type=cluster + nodes 列表），残留将导致启动失败。
     */
    @Deprecated
    public static class ClusterConfig {
        /**
         * 集群节点列表（host:port）。
         */
        private List<String> nodes = new ArrayList<>();

        /**
         * 最大重定向次数。
         */
        private int maxRedirects = 3;

        /**
         * Gets the nodes.
         *
         * @return the result
         */
        public List<String> getNodes() {
            return nodes;
        }

        /**
         * Sets the nodes.
         *
         * @param nodes the nodes value
         */
        public void setNodes(List<String> nodes) {
            this.nodes = nodes;
        }

        /**
         * Gets the max redirects.
         *
         * @return the result
         */
        public int getMaxRedirects() {
            return maxRedirects;
        }

        /**
         * Sets the max redirects.
         *
         * @param maxRedirects the maxRedirects value
         */
        public void setMaxRedirects(int maxRedirects) {
            this.maxRedirects = maxRedirects;
        }
    }
}
