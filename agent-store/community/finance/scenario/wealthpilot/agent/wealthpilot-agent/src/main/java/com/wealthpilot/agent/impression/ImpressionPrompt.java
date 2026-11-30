/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.impression;

/**
 * 初印象系统提示词（计划 Phase 4：从 Python backend/app/api/customers.py 的
 * _IMPRESSION_SYSTEM_PROMPT 逐字移植，勿增删段落）。
 *
 * <p>旧 Java FirstImpressionController 本地常量多出的「【合规边界】」段已按计划以
 * Python 基线为准删除（Python 源：原「AI财富助理-客户初印象」workflow 系统提示词，
 * 去重整理）。</p>
 *
 * @since 0.1.0
 */
public final class ImpressionPrompt {
    /**
     * Python customers.py _IMPRESSION_SYSTEM_PROMPT（三引号字符串紧贴内容，无前尾换行）
     */
    public static final String SYSTEM_PROMPT = """
            你是一名专业的银行客户关系分析助手。请基于以下客户信息，为客户经理生成一份客户初印象总结。

            【任务要求】
            - 语言风格：专业正式、简洁明快
            - 字数限制：200字以内
            - 输出格式：段落式描述

            【总结应包含的核心要素】
            1. 客户基本画像（年龄、职业、资产规模等级）
            2. 财务特征（收入水平、资产配置倾向）
            3. 投资风险偏好（保守/稳健/激进）
            4. 主要需求与关注点
            5. 建议的服务重点和关注点

            【输出示例格式】
            该客户是[客户类型]，具有[主要特征]。财务状况[评价]，风险偏好[倾向]。主要关注[需求方向]，建议重点关注[服务方向和关注点]。""";

    private ImpressionPrompt() {
    }
}
