/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness.issue_fix;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Code rule loading for GitCode issue-fix tasks.
 *
 * <p>Mirrors Python {@code jiuwenswarm/agents/harness/common/auto_harness/issue_fix/code_rules.py}.
 * The rules text is read from {@code code_rule.txt} located beside this class's source on disk,
 * and cached in a single-element holder (the Python uses {@code functools.lru_cache}).
 *
 * @since 0.2.5
 */
public final class CodeRules {

    private static final Logger LOG = LoggerFactory.getLogger(CodeRules.class);

    private static final String CODE_RULE_FILE = "code_rule.txt";

    private static volatile String cachedRules = null;
    private static volatile boolean cacheLoaded = false;

    private CodeRules() {
    }

    /** Load repository code rules for issue-fix prompts (cached after first call). */
    public static String loadCodeRules() {
        if (cacheLoaded) {
            return cachedRules;
        }
        synchronized (CodeRules.class) {
            if (cacheLoaded) {
                return cachedRules;
            }
            cachedRules = loadFromDisk();
            cacheLoaded = true;
            return cachedRules;
        }
    }

    private static String loadFromDisk() {
        Path rulePath = resolveRulePath();
        if (rulePath != null && Files.isRegularFile(rulePath)) {
            try {
                String text = Files.readString(rulePath, StandardCharsets.UTF_8);
                return text.replace("\r\n", "\n").strip();
            } catch (IOException e) {
                LOG.warn("[CodeRules] Failed to read {}: {}", rulePath, e.getMessage());
            }
        }
        return "";
    }

    /**
     * Resolve the path to {@code code_rule.txt}.
     *
     * <p>The Python source looks in {@code Path(__file__).resolve().parent}. In the packaged
     * Java module the file is expected to ship as a classpath resource at
     * {@code com/openjiuwen/swarm/agents/harness/common/auto_harness/issue_fix/code_rule.txt},
     * or beside this class file during development. We try a couple of candidate locations.
     */
    private static Path resolveRulePath() {
        // 1. Beside the compiled .class file (dev / unpacked).
        Path here = classFileLocation();
        if (here != null) {
            Path candidate = here.resolve(CODE_RULE_FILE);
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        // 2. Classpath resource copy under target/classes.
        Path targetClasses = targetClassesDir();
        if (targetClasses != null) {
            Path candidate = targetClasses
                    .resolve("com/openjiuwen/swarm/agents/harness/common/auto_harness/issue_fix")
                    .resolve(CODE_RULE_FILE);
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        // 3. Source-side copy (run from project root before build).
        Path sourceRoot = Paths.get("").toAbsolutePath();
        Path candidate = sourceRoot
                .resolve("jiuwenswarm-agents/src/main/resources/code_rule.txt");
        if (Files.exists(candidate)) {
            return candidate;
        }
        return null;
    }

    private static Path classFileLocation() {
        try {
            String url = CodeRules.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI().toString();
            Path base = Paths.get(url.replace("file:", "").replace("jar:", ""));
            if (Files.isDirectory(base)) {
                return base.resolve("com/openjiuwen/swarm/agents/harness/common/auto_harness/issue_fix");
            }
        } catch (Exception e) {
            LOG.debug("[CodeRules] Could not resolve class file location: {}", e.getMessage());
        }
        return null;
    }

    private static Path targetClassesDir() {
        try {
            String url = CodeRules.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI().toString();
            Path base = Paths.get(url.replace("file:", "").replace("jar:", ""));
            if (Files.isDirectory(base)) {
                return base;
            }
        } catch (Exception e) {
            LOG.debug("[CodeRules] Could not resolve target classes dir: {}", e.getMessage());
        }
        return null;
    }

    /** Build the prompt section that constrains generated code style. */
    public static String formatCodeRulesPrompt() {
        String rules = loadCodeRules();
        if (rules.isEmpty()) {
            return "";
        }
        return "编程规范约束（必须遵守仓库 code_rule.txt）:\n"
                + "以下规范适用于本次 issue 修复产生的所有产品代码和测试代码；"
                + "若 issue 修复方案与规范冲突，必须优先满足规范并在日志中说明取舍。\n"
                + rules + "\n";
    }
}
