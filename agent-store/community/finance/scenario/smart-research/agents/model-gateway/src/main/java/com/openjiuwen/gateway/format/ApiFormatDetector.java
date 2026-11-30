/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.format;

/**
 * 接口格式探测（网关参数方案 2026-09-09 §四 存量迁移）——apiBase 域名为主、模型名为辅。
 * 三处复用：运行时兜底（ApiFormatRegistry.forModelConfig）、管理面表单预选（批2）、
 * 回填迁移器（lead 启动兜底 + 一次性 SQL）。
 * 
 * <p><b>实测设计依据</b>：方言跟端点不跟厂商——同一 glm-5.2 在 bigmodel.cn 用 thinking.type、
 * 在百炼托管用 enable_thinking，故探测以 apiBase 为主、模型名为辅。
 *
 * @since v1.0.0
 */
public final class ApiFormatDetector {
    /**
     * 官方域根常量——{@link #detect} 词表的对外唯一来源，供测试拼装 apiBase 复用，
     * 避免在测试夹具中内联真实域名（合规要求）。取值与 {@link #detect} 内匹配词表一致。
     */
    public static final String DOMAIN_GLM = "open.bigmodel.cn";

    /**
     * DOMAIN_DEEPSEEK 字段。
     */
    public static final String DOMAIN_DEEPSEEK = "api.deepseek.com";

    /**
     * DOMAIN_QWEN 字段。
     */
    public static final String DOMAIN_QWEN = "dashscope.aliyuncs.com";

    /**
     * DOMAIN_SILICONFLOW 字段。
     */
    public static final String DOMAIN_SILICONFLOW = "api.siliconflow.cn";

    /**
     * DOMAIN_DOUBAO_ARK 字段。
     */
    public static final String DOMAIN_DOUBAO_ARK = "ark.cn-beijing.volces.com";

    /**
     * DOMAIN_DOUBAO_GW 字段。
     */
    public static final String DOMAIN_DOUBAO_GW = "volceapi.com";

    /**
     * DOMAIN_OPENAI 字段。
     */
    public static final String DOMAIN_OPENAI = "api.openai.com";

    /**
     * DOMAIN_ANTHROPIC 字段。
     */
    public static final String DOMAIN_ANTHROPIC = "api.anthropic.com";

    private ApiFormatDetector() { }

    /**
     * 探测格式 id。匹配不到 → generic（默认/兜底）。
     * <p>域名词表只收官方域根（避免误伤：'ark' 会误伤任意含 ark 的 URL，不收）。
     *
     * @param apiBase API基础。
     * @param model 模型。
     * @return 返回探测的结果。
     */
    public static String detect(String apiBase, String model) {
        String base = apiBase == null ? "" : apiBase.trim().toLowerCase();
        // apiBase 为主（方言跟端点走）
        if (!base.isEmpty()) {
            if (base.contains("bigmodel.cn") || base.contains("zhipuai") || base.contains("zhipu")) {
                return "glm";
            }
            if (base.contains("deepseek")) {
                return "deepseek";
            }
            if (base.contains("dashscope") || base.contains("aliyuncs") || base.contains("aliyun")) {
                return "qwen";
            }
            // 硅基流动（SiliconFlow）：官方文档核实 thinking 开关=根级 enable_thinking（同 Qwen 百炼格式），
            // 推理模型 DeepSeek-V4/V4-Flash/GLM-5.2/Qwen3 等通用——故归 qwen 格式（ENABLE_THINKING 翻译）。
            // ⚠ 必须在模型名前缀兜底前命中：deepseek/qwen 模型名兜底会让硅基流动 API 走错方言关不掉思考。
            if (base.contains("siliconflow")) {
                return "qwen";
            }
            // 火山方舟：标准 ark.cn-beijing.volces.com + API 网关专用域 *.volceapi.com
            if (base.contains("volces.com") || base.contains("volcengine") || base.contains("volceapi")) {
                return "doubao";
            }
            if (base.contains("api.openai.com")) {
                return "openai";
            }
            if (base.contains("anthropic")) {
                return "anthropic";
            }
        }
        // 模型名辅助（apiBase 缺失/不匹配时）
        String m = model == null ? "" : model.trim().toLowerCase();
        if (m.startsWith("glm")) {
            return "glm";
        }
        if (m.startsWith("deepseek")) {
            return "deepseek";
        }
        if (m.startsWith("qwen") || m.startsWith("qwq")) {
            return "qwen";
        }
        if (m.startsWith("doubao")) {
            return "doubao";
        }
        return "generic";
    }
}
