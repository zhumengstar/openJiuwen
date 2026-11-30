/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.autoconfigure;

import com.openjiuwen.da.assembly.PromptAssemblyLine;
import com.openjiuwen.da.assembly.PromptClauseSource;
import com.openjiuwen.da.assembly.PromptTemplateSource;
import com.openjiuwen.da.assembly.asset.ClauseDirectoryLoader;
import com.openjiuwen.da.assembly.asset.ControlledTemplateStore;
import com.openjiuwen.da.assembly.asset.ResourceText;
import com.openjiuwen.da.assembly.compression.CompressionPromptAssembler;
import com.openjiuwen.da.assembly.compression.CompressionPromptInjector;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.da.assembly.sysprompt.BaseSystemPromptTemplateSource;
import com.openjiuwen.da.assembly.sysprompt.DaSystemPromptAssembler;
import com.openjiuwen.da.assembly.sysprompt.SubagentPromptCatalog;
import com.openjiuwen.da.assembly.sysprompt.SystemPromptInjector;
import com.openjiuwen.da.config.DaPromptAssemblyProducts;
import com.openjiuwen.da.config.DaPromptAssemblyProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 提示词装配自动装配：读取 deepanalyze.prompt-assembly.* 配置，加载模板源与条款源，
 * 开关开启的装配线产出成品提示词字符串。
 *
 * <p>关键承诺：装配失败（元数据不全、模板副本缺失、占位符校验失败）必须启动失败（fail-fast），
 * 不得降级为静默不带条款运行；全部开关关闭时不读取条款、不产出成品，注入器空置（逐字节红线）。</p>
 *
 * @since 0.1.1
 */
@AutoConfiguration
@EnableConfigurationProperties(DaPromptAssemblyProperties.class)
public class DaPromptAssemblyAutoConfiguration {
    /**
     * 压缩装配线配置开关键（条款 enable-flag 必须命中）。
     */
    public static final String COMPRESSION_ENABLE_FLAG = "deepanalyze.prompt-assembly.compression.enabled";

    /**
     * 系统提示词装配线配置开关键（条款 enable-flag 必须命中）。
     */
    public static final String SYSTEM_PROMPT_ENABLE_FLAG = "deepanalyze.prompt-assembly.system-prompt.enabled";

    private static final Logger LOGGER = LoggerFactory.getLogger(DaPromptAssemblyAutoConfiguration.class);
    private static final String CLAUSES_ROOT_LOCATION = "classpath:prompt-assets/clauses";
    private static final String BASE_SYSTEM_PROMPT_LOCATION =
            "classpath:prompt-assets/system-prompt/base-system-prompt.md";
    private static final String TEMPLATE_META_FILE_NAME = "template.meta.yaml";

    /**
     * 构建两条装配线并产出装配产物（开关开启时 fail-fast 装配）。
     *
     * @param properties 装配配置
     * @param resourceLoader 资源加载器
     * @param daProperties DA 宿主配置（压缩取回开关流入装配线）
     * @return 装配产物
     */
    @Bean
    public DaPromptAssemblyProducts daPromptAssemblyProducts(DaPromptAssemblyProperties properties,
            ResourceLoader resourceLoader, DaProperties daProperties) {
        PromptAssemblyLine compressionLine = buildCompressionLine(properties, resourceLoader,
                daProperties.getCompression().isEnableReload());
        PromptAssemblyLine systemPromptLine = buildSystemPromptLine(properties, resourceLoader);
        Optional<String> compressionPrompt = compressionLine.assembleIfEnabled();
        Optional<String> systemPrompt = systemPromptLine.assembleIfEnabled();
        LOGGER.info("prompt assembly completed compressionEnabled={} compressionAssembled={}"
                + " systemPromptEnabled={} systemPromptAssembled={}", compressionLine.isEnabled(),
                compressionPrompt.isPresent(), systemPromptLine.isEnabled(), systemPrompt.isPresent());
        return new DaPromptAssemblyProducts(compressionPrompt, systemPrompt, compressionLine, systemPromptLine);
    }

    /**
     * 构建压缩提示词装配线。
     *
     * @param properties 装配配置
     * @param resourceLoader 资源加载器
     * @param enableReload 压缩取回开关（经注入器透传宿主 Rail）
     * @return 装配线
     */
    private static PromptAssemblyLine buildCompressionLine(DaPromptAssemblyProperties properties,
            ResourceLoader resourceLoader, boolean enableReload) {
        String templateLocation = properties.getCompression().getTemplate();
        String metaLocation = metaLocationOf(templateLocation);
        PromptTemplateSource templateSource = () -> new ControlledTemplateStore(
                ResourceText.read(resourceLoader, templateLocation), ResourceText.read(resourceLoader, metaLocation))
                .load();
        PromptClauseSource clauseSource = new ClauseDirectoryLoader(
                new PathMatchingResourcePatternResolver(resourceLoader), CLAUSES_ROOT_LOCATION,
                properties.getCompression().getClauses(), COMPRESSION_ENABLE_FLAG);
        return new PromptAssemblyLine(templateSource, clauseSource, new CompressionPromptAssembler(),
                new CompressionPromptInjector(enableReload), properties.getCompression().isEnabled());
    }

    private static PromptAssemblyLine buildSystemPromptLine(DaPromptAssemblyProperties properties,
            ResourceLoader resourceLoader) {
        PromptTemplateSource templateSource = () -> new BaseSystemPromptTemplateSource(
                ResourceText.read(resourceLoader, BASE_SYSTEM_PROMPT_LOCATION)).load();
        // 基础段落体系为中文（迁移自 DA 主 Agent 系统提示词），条款首选 zh 变体
        PromptClauseSource clauseSource = new ClauseDirectoryLoader(
                new PathMatchingResourcePatternResolver(resourceLoader), CLAUSES_ROOT_LOCATION,
                systemPromptClauseNames(properties), SYSTEM_PROMPT_ENABLE_FLAG, "zh");
        return new PromptAssemblyLine(templateSource, clauseSource, new DaSystemPromptAssembler(),
                new SystemPromptInjector(), properties.getSystemPrompt().isEnabled());
    }

    private static List<String> systemPromptClauseNames(DaPromptAssemblyProperties properties) {
        List<String> names = new ArrayList<>(properties.getSystemPrompt().getClauses());
        // 反幻觉条款经档位配置解析（主 Agent 角色为 general）；none 时不装配
        String antiHallucinationClause =
                properties.getSystemPrompt().resolveAntiHallucinationClause("general");
        if (!antiHallucinationClause.isEmpty() && !names.contains(antiHallucinationClause)) {
            names.add(antiHallucinationClause);
        }
        return names;
    }

    private static String metaLocationOf(String templateLocation) {
        int slash = templateLocation.lastIndexOf('/');
        if (slash < 0) {
            return TEMPLATE_META_FILE_NAME;
        }
        return templateLocation.substring(0, slash + 1) + TEMPLATE_META_FILE_NAME;
    }

    /**
     * 子 Agent 提示词目录 Bean（FEAT-054 §3.5 子 Agent 定义族；消费通道为工具团队
     * delegate_task/workflow_run 交付后接线，deepanalyze.subagents.enabled 总开关）。
     *
     * @param resourceLoader 资源加载器
     * @return 子 Agent 提示词目录
     */
    @Bean
    @ConditionalOnProperty(prefix = "deepanalyze.subagents", name = "enabled", havingValue = "true",
            matchIfMissing = true)
    public SubagentPromptCatalog subagentPromptCatalog(ResourceLoader resourceLoader) {
        return new SubagentPromptCatalog(resourceLoader);
    }
}
