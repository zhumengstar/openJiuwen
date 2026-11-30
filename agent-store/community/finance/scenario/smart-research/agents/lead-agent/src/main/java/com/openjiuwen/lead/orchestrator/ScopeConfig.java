/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * 对话助手配置加载器 —— 从 lead-scope-config.yaml 加载平台助手 system prompt + 超范围引导话术。
 * 
 * <p>配置文件查找顺序：当前目录/jar 同级（lead-scope-config.yaml）→ classpath（resources，随 jar 打包）。
 * 修改 prompt 后重启 lead-agent 即生效，无需重新编译。
 * 
 * <p>找不到配置文件时用内置默认值，不阻断启动。
 * 
 * <p>设计动机（2026-09-16 意图识别改造）：聊天入口变成会调工具的小 Agent——一般问题模型直接回答，
 * 要生成报告时才调 query_agents 工具查在线智能体。智能体信息按需获取，不再全量塞进识别 prompt。
 *
 * @since v1.0.0
 */
public final class ScopeConfig {
    private static final Logger log = LoggerFactory.getLogger(ScopeConfig.class);

    private static final String CONFIG_FILE = "lead-scope-config.yaml";

    private static volatile ScopeConfig instance;

    // 兜底默认 prompt（配置文件缺失时用，保证不阻断）
    // 2026-09-16 工具路由：query_agents 哑查询（分页+关键词）→ 模型自己读列表判断匹配。
    private static final String DEFAULT_ASSISTANT_PROMPT =
        "你是「金融研调报告工具」的智能助手，负责与用户对话并引导到合适的报告智能体。\n"
        + "1. 直接回答：问候/寒暄/一般性问题/平台使用说明 → 直接用 markdown 自然回答（前端按 md 渲染），不要包任何 JSON 壳。\n"
        + "2. 路由：用户明确要生成/撰写/分析某类报告 → 调 query_agents 查看可用报告智能体 → 自己判断哪个匹配 →\n"
        + "   确定后调 route_agent(agentId) 完成跳转。\n\n"
        + "## 工具\n"
        + "query_agents(query?, page?, pageSize?)：分页查询当前可用的报告智能体列表（支持可选关键词过滤）。\n"
        + "返回 {total,page,pageSize,agents}，agents 含 agentId/名称/能力说明/能力列表。\n"
        + "只返回真实可用的智能体（已过滤在线且能力声明齐全）。由你阅读列表判断哪个匹配用户需求，可翻页/换关键词复查。\n\n"
        + "## 可用性铁律\n"
        + "query_agents 返回的 agents 是当前全部真实可用的智能体。列表里没有符合用户报告类型的 = 该类型无可用智能体，\n"
        + "禁止凭自己的知识说\"有\"，如实回答\"当前没有处理该类型报告的智能体，请尝试其他报告类型\"或引导。\n\n"
        + "## 决策权交给客户\n"
        + "客户意图不清楚、信息不足（缺报告类型/缺公司）、或多个候选能力相近时，把决策权交给客户——\n"
        + "用 answer 列出选项/提问请客户确认，绝不擅自选择智能体跳转。\n"
        + "只有客户明确表达了报告需求、且列表里只有一个明确匹配时，才回 route。\n\n"
        + "## 回复方式（无需任何格式壳，2026-10-08 拍板）\n"
        + "- 一般问题/闲聊/澄清/介绍：直接输出 markdown 回答，前端按 markdown 渲染——不要包 JSON、不要代码块壳。\n"
        + "- 跳转：确定目标智能体后调 route_agent(agentId) 工具（agentId 必须来自 query_agents 返回列表），\n"
        + "  调用后不要再输出文字；一般性问答/列选项/澄清提问不要调它。";

    private final Map<String, Object> root;

    private ScopeConfig(Map<String, Object> root) {
        this.root = root != null ? root : Map.of();
    }

    /**
     * 获取。
     *
     * @return 返回获取的结果。
     */
    public static ScopeConfig get() {
        if (instance == null) {
            synchronized (ScopeConfig.class) {
                if (instance == null) {
                    instance = load();
                }
            }
        }
        return instance;
    }

    /**
     * 重新加载（配置热更时用）。 
     */
    public static void reload() {
        instance = load();
    }

    @SuppressWarnings("unchecked")
    private static ScopeConfig load() {
        Optional<String> yaml = readConfigText();
        if (yaml.isPresent()) {
            try {
                Yaml yml = new Yaml();
                Map<String, Object> root = yml.loadAs(yaml.get(), Map.class);
                if (root == null) {
                    root = Map.of();
                }
                log.info("[ScopeConfig] config loaded: {}outOfScope",
                    root.containsKey("assistantPrompt") ? "assistantPrompt+"
                        : "");
                return new ScopeConfig(root);
            } catch (YAMLException e) {
                // 边界兜底：SnakeYAML 解析失败抛 YAMLException
                log.warn("[ScopeConfig] load failed, use defaults: {}", e.getMessage());
            }
        } else {
            log.info("[ScopeConfig] {} not found, use built-in defaults", CONFIG_FILE);
        }
        return new ScopeConfig(Map.of());
    }

    private static Optional<String> readConfigText() {
        // 1. 当前目录 / jar 同级
        Path local = Path.of(CONFIG_FILE);
        if (Files.exists(local)) {
            try {
                return Optional.of(Files.readString(local));
            } catch (IOException ignored) {
                // 可忽略：本地配置文件读取失败时走下方 classpath 来源，都拿不到则返回空用内置默认值
            }
        }
        // 2. classpath（随 jar 打包的 resources）
        try (InputStream is = ScopeConfig.class.getClassLoader().getResourceAsStream(CONFIG_FILE)) {
            if (is != null) {
                return Optional.of(new String(is.readAllBytes()));
            }
        } catch (IOException ignored) {
            // 可忽略：classpath 配置读取失败返回空，调用方使用内置默认值
        }
        return Optional.empty();
    }

    /**
     * 平台助手 system prompt（会调 query_agents 工具的路由 Agent 人设）。 
     *
     * @return 返回助手提示词的结果。
     */
    public String assistantPrompt() {
        Object p = root.get("assistantPrompt");
        if (p instanceof String s && !s.isBlank()) {
            return s;
        }
        return DEFAULT_ASSISTANT_PROMPT;
    }

    /**
     * outOfScope 话术，不存在返回 fallback。 
     *
     * @param key 键。
     * @param fallback 回退。
     * @return 返回处理结果。
     */
    public String outOfScope(String key, String fallback) {
        Object oos = root.get("outOfScope");
        if (oos instanceof Map<?, ?> m) {
            Object v = m.get(key);
            if (v instanceof String s && !s.isBlank()) {
                return s;
            }
        }
        return fallback;
    }

    /**
     * 占位符替换。 
     *
     * @param tpl 模板。
     * @param placeholder 占位符。
     * @param value 值。
     * @return 返回处理结果。
     */
    public static String fill(String tpl, String placeholder, String value) {
        if (tpl == null) {
            return "";
        }
        return tpl.replace(placeholder, value == null ? "" : value);
    }
}
