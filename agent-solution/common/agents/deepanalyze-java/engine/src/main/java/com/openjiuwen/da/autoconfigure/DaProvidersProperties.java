/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * Provider 探测配置（deepanalyze.providers.*——FEAT-069 读方消失改造的
 * 宿主配置面：/api/agents/providers 端点数据源由 settings 表改本清单，
 * 出参结构不变）。
 *
 * @since 0.1.4
 */
@ConfigurationProperties(prefix = "deepanalyze")
public class DaProvidersProperties {
    /** Provider 清单（deepanalyze.providers 直列表——L2 §6.1 契约）；空清单时端点返回空列表。 */
    private List<ProviderEntry> providers = new ArrayList<>();

    /**
     * 单个 Provider 探测条目。
     */
    public static class ProviderEntry {
        /** Provider 标识。 */
        private String id;

        /** 展示名。 */
        private String name;

        /** 接入端点。 */
        private String baseUrl;

        /** 密钥（环境变量注入）。 */
        private String apiKey;

        /** 探测模型名。 */
        private String model;

        /**
         * 读取标识。
         *
         * @return 标识
         */
        public String getId() {
            return id;
        }

        /**
         * 设置标识。
         *
         * @param id 标识
         */
        public void setId(String id) {
            this.id = id;
        }

        /**
         * 读取展示名。
         *
         * @return 展示名
         */
        public String getName() {
            return name;
        }

        /**
         * 设置展示名。
         *
         * @param name 展示名
         */
        public void setName(String name) {
            this.name = name;
        }

        /**
         * 读取接入端点。
         *
         * @return 端点
         */
        public String getBaseUrl() {
            return baseUrl;
        }

        /**
         * 设置接入端点。
         *
         * @param baseUrl 端点
         */
        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        /**
         * 读取密钥。
         *
         * @return 密钥
         */
        public String getApiKey() {
            return apiKey;
        }

        /**
         * 设置密钥。
         *
         * @param apiKey 密钥
         */
        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        /**
         * 读取探测模型名。
         *
         * @return 模型名
         */
        public String getModel() {
            return model;
        }

        /**
         * 设置探测模型名。
         *
         * @param model 模型名
         */
        public void setModel(String model) {
            this.model = model;
        }
    }

    /**
     * 读取 Provider 清单。
     *
     * @return 清单
     */
    public List<ProviderEntry> getProviders() {
        return providers;
    }

    /**
     * 设置 Provider 清单。
     *
     * @param providers 清单
     */
    public void setProviders(List<ProviderEntry> providers) {
        this.providers = providers;
    }
}
