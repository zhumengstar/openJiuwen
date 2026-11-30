/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.leadout;

import com.moaagent.agent.leadout.RuleServiceLeadOutResolver;

import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.io.ResourceLoader;

import java.util.List;

/**
 * ServiceLeadOutRuleResource
 *
 * @since 2026-10-06
 */
public final class ServiceLeadOutRuleResource {
    private ServiceLeadOutRuleResource() { }

    /**
     * load
     *
     * @param location location
     * @param loader loader
     * @return {@code List<RuleServiceLeadOutResolver.Rule>}
     */
    public static List<RuleServiceLeadOutResolver.Rule> load(String location, ResourceLoader loader) {
        if (location == null || location.isBlank()) {
            return List.of();
        }
        if (!location.startsWith("classpath:") && !location.startsWith("file:")) {
            throw new IllegalArgumentException("服务带出规则仅支持 classpath: 或 file: 资源");
        }
        var yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(loader.getResource(location));
        var properties = yaml.getObject();
        if (properties == null) {
            throw new IllegalArgumentException("服务带出规则资源为空");
        }
        return new Binder(new MapConfigurationPropertySource(properties))
                .bind("rules", Bindable.listOf(RuleServiceLeadOutResolver.Rule.class))
                .orElseThrow(() -> new IllegalArgumentException("规则资源必须包含非空 rules 列表"));
    }
}
