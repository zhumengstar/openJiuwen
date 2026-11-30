/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runtime configuration for the tool safety guardrail.
 *
 * <p>An agent lists its configuration files in {@code spring.config.import} and the platform merges
 * them before this object is bound; layering and its strictness discipline are the configuration
 * author's, not this class's. Structures that layers are meant to override entry by entry are maps
 * rather than lists, because a list is replaced whole by the highest-priority source that defines
 * it — writing rules as a list would make a lower layer's entries disappear.</p>
 *
 * <p>Unknown fields are rejected: a mistyped key would otherwise bind nothing and leave the
 * guardrail quietly narrower or wider than intended.</p>
 *
 * @since 0.1.1
 */
@ConfigurationProperties(prefix = "openjiuwen.service.guardrail", ignoreUnknownFields = false)
public class RuntimeGuardrailProperties {
    private boolean enabled;

    private List<String> allowedTools = List.of();

    private String defaults;

    private Map<String, String> tools = new LinkedHashMap<>();

    private Map<String, RuleProperties> rules = new LinkedHashMap<>();

    private Map<String, FileGuardProperties> fileGuard = new LinkedHashMap<>();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public List<String> getAllowedTools() {
        return allowedTools;
    }

    public void setAllowedTools(List<String> allowedTools) {
        this.allowedTools = allowedTools == null ? List.of() : allowedTools;
    }

    public String getDefaults() {
        return defaults;
    }

    public void setDefaults(String defaults) {
        this.defaults = defaults;
    }

    public Map<String, String> getTools() {
        return tools;
    }

    public void setTools(Map<String, String> tools) {
        this.tools = tools == null ? new LinkedHashMap<>() : tools;
    }

    public Map<String, RuleProperties> getRules() {
        return rules;
    }

    public void setRules(Map<String, RuleProperties> rules) {
        this.rules = rules == null ? new LinkedHashMap<>() : rules;
    }

    public Map<String, FileGuardProperties> getFileGuard() {
        return fileGuard;
    }

    public void setFileGuard(Map<String, FileGuardProperties> fileGuard) {
        this.fileGuard = fileGuard == null ? new LinkedHashMap<>() : fileGuard;
    }

    /**
     * One command-level rule. The map key is the rule identifier.
     *
     * @since 0.1.1
     */
    public static class RuleProperties {
        private String pattern;

        private String action;

        private List<String> tools;

        public String getPattern() {
            return pattern;
        }

        public void setPattern(String pattern) {
            this.pattern = pattern;
        }

        public String getAction() {
            return action;
        }

        public void setAction(String action) {
            this.action = action;
        }

        public List<String> getTools() {
            return tools;
        }

        public void setTools(List<String> tools) {
            this.tools = tools;
        }
    }

    /**
     * Read and write decisions for one guarded path prefix.
     *
     * <p>The map key is a label of the author's choosing and the guarded path is a field. A path
     * cannot be the key: the configuration binder eats the separators in a key, so
     * {@code /etc/shadow} would arrive as {@code etcshadow} and guard nothing.</p>
     *
     * @since 0.1.1
     */
    public static class FileGuardProperties {
        private String path;

        private String read;

        private String write;

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getRead() {
            return read;
        }

        public void setRead(String read) {
            this.read = read;
        }

        public String getWrite() {
            return write;
        }

        public void setWrite(String write) {
            this.write = write;
        }
    }
}
