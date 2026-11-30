/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.audit;

/**
 * 审核Agent的模型配置，支持从环境变量读取默认值。
 *
 * <p>文本模型（主agent编排 + 纯文本子agent）使用DeepSeek V4 Pro；
 * 视觉模型（图片分类/合规性/相关性审核）使用阿里云百炼 qwen3-vl-plus 多模态模型。</p>
 *
 * @since 2026-09-07
 */
public class AuditModelConfig {
    // ===== 文本模型（DeepSeek） =====
    private String textProvider;
    private String textApiKey;
    private String textApiBase;
    private String textModel;

    // ===== 视觉模型（阿里云百炼 qwen3-vl-plus 多模态） =====
    private String visionProvider;
    private String visionApiKey;
    private String visionApiBase;
    private String visionModel;

    public AuditModelConfig() {
        // 全部从环境变量读取；API Key 不设默认值，缺失时快速失败并提示所需变量
        this.textProvider = envOrDefault("TEXT_PROVIDER", "DeepSeek");
        this.textApiKey = requireEnv("DEEPSEEK_API_KEY");
        this.textApiBase = envOrDefault("DEEPSEEK_BASE_URL", "https://api.deepseek.com");
        this.textModel = envOrDefault("DEEPSEEK_MODEL", "deepseek-v4-pro");

        this.visionProvider = envOrDefault("VISION_PROVIDER", "OpenAI");
        this.visionApiKey = requireEnv("VISION_API_KEY");
        this.visionApiBase = requireEnv("VISION_BASE_URL");
        this.visionModel = envOrDefault("VISION_MODEL", "qwen3-vl-plus");
    }

    private static String envOrDefault(String key, String defaultValue) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? defaultValue : value;
    }

    private static String requireEnv(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少必需的环境变量 " + key
                    + "。API Key 只通过环境变量传入，不写入仓库文件。"
                    + "示例（PowerShell）：$env:" + key + "='sk-xxx'");
        }
        return value;
    }

    /**
     * 从环境变量构造模型配置。
     *
     * @return 模型配置
     */
    public static AuditModelConfig fromEnv() {
        return new AuditModelConfig();
    }

    public String getTextProvider() {
        return textProvider;
    }

    public AuditModelConfig setTextProvider(String textProvider) {
        this.textProvider = textProvider;
        return this;
    }

    public String getTextApiKey() {
        return textApiKey;
    }

    public AuditModelConfig setTextApiKey(String textApiKey) {
        this.textApiKey = textApiKey;
        return this;
    }

    public String getTextApiBase() {
        return textApiBase;
    }

    public AuditModelConfig setTextApiBase(String textApiBase) {
        this.textApiBase = textApiBase;
        return this;
    }

    public String getTextModel() {
        return textModel;
    }

    public AuditModelConfig setTextModel(String textModel) {
        this.textModel = textModel;
        return this;
    }

    public String getVisionProvider() {
        return visionProvider;
    }

    public AuditModelConfig setVisionProvider(String visionProvider) {
        this.visionProvider = visionProvider;
        return this;
    }

    public String getVisionApiKey() {
        return visionApiKey;
    }

    public AuditModelConfig setVisionApiKey(String visionApiKey) {
        this.visionApiKey = visionApiKey;
        return this;
    }

    public String getVisionApiBase() {
        return visionApiBase;
    }

    public AuditModelConfig setVisionApiBase(String visionApiBase) {
        this.visionApiBase = visionApiBase;
        return this;
    }

    public String getVisionModel() {
        return visionModel;
    }

    public AuditModelConfig setVisionModel(String visionModel) {
        this.visionModel = visionModel;
        return this;
    }
}
