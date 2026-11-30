/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly;

import java.util.List;
import java.util.Optional;

/**
 * 提示词装配线：一条装配线 = 模板源 + 条款源 + 装配器 + 注入器。
 *
 * <p>压缩提示词与系统提示词两条装配线复用本骨架；新增装配线复用同一抽象，不推翻既有结构。</p>
 *
 * @since 0.1.1
 */
public class PromptAssemblyLine {
    private final PromptTemplateSource templateSource;
    private final PromptClauseSource clauseSource;
    private final PromptAssembler assembler;
    private final PromptInjector injector;
    private final boolean isEnabled;

    /**
     * 构造装配线。
     *
     * @param templateSource 模板源
     * @param clauseSource 条款源
     * @param assembler 装配器
     * @param injector 注入器
     * @param isEnabled 装配线开关（false 时不装配、不产出，注入器空置）
     */
    public PromptAssemblyLine(PromptTemplateSource templateSource, PromptClauseSource clauseSource,
            PromptAssembler assembler, PromptInjector injector, boolean isEnabled) {
        this.templateSource = templateSource;
        this.clauseSource = clauseSource;
        this.assembler = assembler;
        this.injector = injector;
        this.isEnabled = isEnabled;
    }

    /**
     * 开关开启时装配成品；关闭时不读取条款、不产出成品。
     *
     * <p>开启态装配后执行在场性校验：每条已启用条款元数据声明的 presence-markers
     * 全部出现在成品中，缺一即装配失败（fail-fast）。</p>
     *
     * @return 成品字符串；开关关闭时为 {@link Optional#empty()}
     * @throws DaAssetException 装配失败（元数据不全、模板副本缺失、占位符校验失败、在场性校验失败）时抛出
     */
    public Optional<String> assembleIfEnabled() {
        if (!isEnabled) {
            return Optional.empty();
        }
        TemplateContent template = templateSource.load();
        List<ClauseContent> clauses = clauseSource.loadEnabled();
        String assembled = assembler.assemble(template, clauses);
        verifyPresenceMarkers(assembled, clauses);
        return Optional.of(assembled);
    }

    private static void verifyPresenceMarkers(String assembled, List<ClauseContent> clauses) {
        for (ClauseContent clause : clauses) {
            for (String marker : clause.presenceMarkers()) {
                if (!assembled.contains(marker)) {
                    throw new DaAssetException("presence marker missing in assembled prompt clause="
                            + clause.name() + " marker=" + marker);
                }
            }
        }
    }

    /**
     * 获取本线注入器（仅开关开启且已产出成品时由构建方调用）。
     *
     * @return 注入器
     */
    public PromptInjector getInjector() {
        return injector;
    }

    /**
     * 本线开关状态。
     *
     * @return true 表示开关开启
     */
    public boolean isEnabled() {
        return isEnabled;
    }
}
