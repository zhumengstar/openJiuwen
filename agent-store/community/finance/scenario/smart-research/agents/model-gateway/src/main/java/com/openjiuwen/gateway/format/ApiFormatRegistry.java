/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.format;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 接口格式注册表（网关参数方案 2026-09-09 §四）——格式枚举的唯一事实源。
 * 修正/新增格式 = 改/加一条 {@link ApiFormatSpec} 记录 + 更新快照单测，不动翻译代码。
 * 
 * <p><b>✓ = 2026-09-09 拉官方文档实测核实；2026-09-10 与第二来源交叉复核补充</b>
 * （deepseek/glm/qwen 三类官方文档深度思考章节）；
 * ⚠️ = 待核实（thinkingStyle=NONE 不进翻译白名单）。
 * 
 * <p><b>实测关键结论</b>：三家新系列默认全开思考（deepseek V4 / GLM / Qwen3.8-3.7）→
 * 「追求速度的链路必须显式发 off」且翻译必须精确（qwen=enable_thinking:false、
 * glm/deepseek=thinking:{type:disabled}）；方言跟端点不跟厂商（同一 glm-5.2 在 bigmodel.cn
 * 用 thinking.type、在百炼托管用 enable_thinking）→ 格式必须按 model_config 行配置，
 * 探测以 apiBase 为主（ApiFormatDetector）、provider 列值兜底。
 *
 * @since v1.0.0
 */
public final class ApiFormatRegistry {
    /** ✓ deepseek（V4 单模型内切模式，旧 chat/reasoner 双名分流已废弃）。
     * 2026-09-10 核实补充：V4 的 max_tokens=回答+思维链之和（与 Qwen/GLM 仅回答不同）；
     * 思考模式下 temperature/top_p 传入不报错但被静默忽略。 */
    public static final ApiFormatSpec DEEPSEEK = new ApiFormatSpec(
            "deepseek", "DeepSeek 方言",
            ApiFormatSpec.ThinkingParamStyle.THINKING_TYPE,
            "reasoning_effort",            // 根级，low/high/max，默认 high
            null,
            true,                          // thinking:{type:enabled|disabled}，默认 enabled
            null,                          // 无温度锁
            new double[]{0, 2},            // temperature [0,2] 默认 1（思考模式下静默无效，见末位标志）
            new double[]{0, 1},            // top_p [0,1] 默认 1（同上）
            new String[]{},                // 无可关特例（V4 单模型内切模式，可关）
            new String[]{},
            new String[]{"low", "high", "max"},  // reasoning_effort 档（medium/xhigh 上游自行映射 high）
            Map.of(),                      // 无模型族档位差异
            "max_tokens",
            false,
            true);                         // V4 思考模式 temp/top_p 静默无效——翻译层照发但告警

    /** ✓ glm（bigmodel.cn 对话补全；注意 temperature [0,1] 限两位小数，不是 OpenAI 的 0~2）。 */
    public static final ApiFormatSpec GLM = new ApiFormatSpec(
            "glm", "GLM 方言",
            ApiFormatSpec.ThinkingParamStyle.THINKING_TYPE,
            "thinking.reasoning_effort",   // 嵌套，默认 max，仅 GLM-5.2+；GLM-5.3 仅 low/high/max
            null,
            true,                          // thinking:{type:enabled|disabled}，默认 enabled
            null,                          // 无温度锁（do_sample=false 时 temp/top_p 失效，经 extra 发）
            new double[]{0, 1},            // temperature [0,1] 限两位小数（clampTemperature 特判）
            new double[]{0.01, 1},         // top_p [0.01,1] 默认 0.95
            new String[]{"glm-5.3", "glm-4.7", "glm-4.5v"},  // 恒开思考模型族（含 5.3-FLASH/4.7x/4.5V）
            new String[]{},
            new String[]{"none", "minimal", "low", "medium", "high", "max"},  // thinking.reasoning_effort 档（5.2 七档）
            Map.of("glm-5.3", new String[]{"low", "high", "max"}),  // 5.3 档位收窄（5.3-FLASH 同前缀覆盖，2026-09-10 核实）
            "max_tokens",
            false,
            false);

    /** ✓ qwen（百炼 OpenAI 兼容方式；enable_thinking/thinking_budget 均为 body 根级非标参数）。 */
    public static final ApiFormatSpec QWEN = new ApiFormatSpec(
            "qwen", "Qwen 方言",
            ApiFormatSpec.ThinkingParamStyle.ENABLE_THINKING,
            null,                          // 不走 effort：qwen3.8 虽支持 reasoning_effort(xhigh/medium/low) 但与
            // thinking_budget 互斥（同发报错，2026-09-10 核实）——力度统一交 budget 单路径规避
            "thinking_budget",             // 根级；默认值两处官方口径不一致（试用页 1~32768/4000、API 文档口径=
            // 模型最大思维链长度），网关不发默认值仅显式设置时下发，无实际风险
            true,                          // enable_thinking:true|false，Qwen3.8/3.7 默认开
            null,
            new double[]{0, 2},
            new double[]{0, 1},
            // QwQ + qwen3.7-max-preview/-2026-05-17 关不掉（恒思考；2026-09-10 核实：
            // 这两个仅思考快照必须精确前缀匹配，不能裸写 qwen3.7-max——本尊及其 -2026-05-20/
            // -2026-06-08 快照是混合模型可关，用户线上踩到 preview 关按钮可点后才补进表）
            new String[]{"qwq", "qwen3.7-max-preview", "qwen3.7-max-2026-05-17"},
            new String[]{"-thinking"},     // 仅思考模式 *-thinking* 关不掉
            new String[]{},                // 无 effort 参数（力度交 thinking_budget）
            Map.of(),                      // 无模型族档位差异
            "max_tokens",
            false,                         // 商业版支持非流式（开源版思考仅流式，能力边界记录在案）
            false);

    /** ⚠️ openai（待核实：reasoning_effort none 仅 gpt-5.1+；chat completions 不返回思考内容）。 */
    public static final ApiFormatSpec OPENAI = new ApiFormatSpec(
            "openai", "OpenAI 官方",
            ApiFormatSpec.ThinkingParamStyle.NONE,
            null, null,
            false,                         // chat completions 无思考开关（o 系恒推理、gpt 系恒不推理）
            null,
            new double[]{0, 2},
            new double[]{0, 1},
            new String[]{},                // o 系恒推理、gpt 系恒不推理，无模型族可关特例
            new String[]{},
            new String[]{"none", "low", "medium", "high"},  // reasoning_effort 档（none 仅 gpt-5.1+，待核实）
            Map.of(),
            "max_tokens",                  // o 系/gpt-5 特例 max_completion_tokens → tokenField(model)
            false,
            false);

    /** ✓ doubao（火山方舟 Ark OpenAI 兼容；2026-09-10 拉官方文档核实激活，用户线上踩到 volceapi 端点后补）：
     * thinking:{type:enabled|disabled}（Doubao-Seed-1.6 三态含 auto 模型自判）；响应 message./delta.reasoning_content；
     * 思考深度=thinking.depth(min/medium/high/auto 默认 auto)——与 thinking.budget_tokens 互斥（同发 400），
     * 力度单路径暂不接（depth/budget 均不发仅 on/off）；思考专属模型（名字含 thinking，如 Doubao-1.5-thinking-pro）关不掉；
     * usage.completion_tokens_details.reasoning_tokens。来源 volcengine.com/docs/82379/1449737、/1330625。 */
    public static final ApiFormatSpec DOUBAO = new ApiFormatSpec(
            "doubao", "豆包 方言",
            ApiFormatSpec.ThinkingParamStyle.THINKING_TYPE,
            null,                          // 深度参数 thinking.depth 非 effort 命名且与 budget 互斥，暂不接（仅 on/off）
            null,
            true,                          // thinking.type 可关（Seed 1.6 三态）
            null,
            new double[]{0, 2},
            new double[]{0, 1},
            new String[]{},
            new String[]{"thinking"},      // 思考专属模型（*thinking*）关不掉（同 qwen -thinking 口径）
            new String[]{},
            Map.of(),
            "max_tokens",
            false,
            false);

    /** ⚠️ anthropic（原生协议非 chat/completions，网关本就走不通；核实前 UI 隐藏）。 */
    public static final ApiFormatSpec ANTHROPIC = new ApiFormatSpec(
            "anthropic", "Anthropic",
            ApiFormatSpec.ThinkingParamStyle.NONE,
            null, null,
            false,
            1.0,                           // 传闻思考时温度锁 1.0，随 NONE 一并待核实
            new double[]{0, 1},
            new double[]{0, 1},
            new String[]{},                // 核实前 UI 隐藏
            new String[]{},
            new String[]{},
            Map.of(),
            "max_tokens",
            false,
            false);

    /** 兜底：其他一切 OpenAI 兼容端点——不翻译（仅 temp/top_p/token 字段基本盘），extra 透传。 */
    public static final ApiFormatSpec GENERIC = new ApiFormatSpec(
            "generic", "通用（无厂商扩展）",
            ApiFormatSpec.ThinkingParamStyle.NONE,
            null, null,
            false,                         // 未知端点不乱发思考字段
            null,
            new double[]{0, 2},
            new double[]{0, 1},
            new String[]{},                // 未知端点无能力声明
            new String[]{},
            new String[]{},
            Map.of(),
            "max_tokens",
            false,
            false);

    /** 管理面「接口格式」下拉值域（UI 批2 消费；顺序即展示序）。 */
    public static final List<ApiFormatSpec> ALL = List.of(
            DEEPSEEK, GLM, QWEN, OPENAI, DOUBAO, GENERIC);
    private static final Map<String, ApiFormatSpec> REGISTRY = Map.of(
            DEEPSEEK.id(), DEEPSEEK,
            GLM.id(), GLM,
            QWEN.id(), QWEN,
            OPENAI.id(), OPENAI,
            DOUBAO.id(), DOUBAO,
            ANTHROPIC.id(), ANTHROPIC,
            GENERIC.id(), GENERIC);

    private ApiFormatRegistry() { }

    /**
     * 按 id 取（未知 id → {@link Optional#empty()}；调用方走 forModelConfig 兜底探测）。
     *
     * @param id ID。
     * @return 命中的格式声明；未注册返回 empty（G.MET.06：缺失值用 Optional）
     */
    public static Optional<ApiFormatSpec> get(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(REGISTRY.get(id.trim().toLowerCase()));
    }

    /**
     * provider 值域白名单校验（管理面增改入口用；未知值引导改 generic）。 
     *
     * @param id ID。
     * @return 返回处理结果。
     */
    public static boolean known(String id) {
        return get(id).isPresent();
    }

    /**
     * model_config 行 → 格式声明：provider 列值在注册表内即用（回填 SQL 之后的常态），
     * 否则按 apiBase 域名 + 模型名探测（provider 列存量值全 "openai" 的失真兜底——
     * SQL 回填漏跑时运行时仍正确，方言跟端点走）。
     *
     * @param provider 提供者。
     * @param apiBase API基础。
     * @param model 模型。
     * @return 返回处理结果。
     */
    public static ApiFormatSpec forModelConfig(String provider, String apiBase, String model) {
        ApiFormatSpec byProvider = get(provider).orElse(null);
        if (byProvider != null && !ApiFormatSpec.ThinkingParamStyle.NONE.equals(byProvider.thinkingStyle())) {
            return byProvider;
        }
        // provider 缺失/未知，或命中"待核实 NONE"格式但端点域明显是国产三家 → 探测兜底
        // （存量行 provider 全 "openai" 时 deepseek/glm/qwen 端点必须落到正确格式）
        String detected = ApiFormatDetector.detect(apiBase, model);
        ApiFormatSpec byDetect = get(detected).orElse(null);
        if (byProvider == null) {
            return byDetect != null ? byDetect : GENERIC;
        }
        // provider 声明与探测不一致时以探测为准（provider 列失真是存量已知问题）；探测也无果 → provider 声明
        if (byDetect != null && !byDetect.id().equals(byProvider.id())) {
            ApiFormatSpec declared = get(byProvider.id()).orElse(null);
            // 探测到的比声明的更"懂行"（声明是 openai/generic 这类失真值）→ 用探测
            if (isOpenaiLike(declared) && !isOpenaiLike(byDetect)) {
                return byDetect;
            }
            return declared;
        }
        return byProvider;
    }

    private static boolean isOpenaiLike(ApiFormatSpec s) {
        return s == null || "openai".equals(s.id()) || "generic".equals(s.id());
    }
}
