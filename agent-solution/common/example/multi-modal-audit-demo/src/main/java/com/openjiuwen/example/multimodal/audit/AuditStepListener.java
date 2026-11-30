/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.audit;

import java.util.Map;

/**
 * 审核流水线步骤回调监听器。
 *
 * <p>用于把 {@link AuditPipeline} 每一步的结构化结果实时推送给调用方（如内嵌 HTTP 服务），
 * 从而支持前端按步骤展示审核过程。</p>
 *
 * @since 2026-09-07
 */
public interface AuditStepListener {
    /**
     * 某一步完成时回调。
     *
     * @param step   步骤友好名称（如"图片分类"）
     * @param result 该步的结构化结果
     */
    void onStep(String step, Map<String, Object> result);

    /**
     * 全部步骤完成、最终报告生成后回调。
     *
     * @param report 最终审核报告
     */
    void onDone(Map<String, Object> report);

    /**
     * 任一步发生异常时回调。
     *
     * @param error 异常信息
     */
    void onError(Throwable error);
}
