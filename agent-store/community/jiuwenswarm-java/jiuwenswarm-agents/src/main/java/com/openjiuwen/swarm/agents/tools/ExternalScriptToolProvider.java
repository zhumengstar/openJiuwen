/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.swarm.common.ExecutableCatalog;
import com.openjiuwen.swarm.common.ExternalScriptRunner;
import com.openjiuwen.swarm.common.SensitiveDataFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Exposes packaged Python/Node skill entry points through the fixed executable catalog. */
public final class ExternalScriptToolProvider implements SwarmToolProvider {
    private static final int MAX_ARGUMENTS = 64;
    private static final int MAX_ARGUMENT_LENGTH = 8192;
    private static final long MAX_TIMEOUT_SECONDS = 1800;

    @Override
    public String id() {
        return "swarm.external-scripts";
    }

    @Override
    public int order() {
        return 90;
    }

    @Override
    public List<Tool> createTools(SwarmToolContext context) {
        ExecutableCatalog catalog = new ExecutableCatalog();
        List<String> executableIds = catalog.descriptors().stream().map(ExecutableCatalog.Descriptor::id).toList();
        List<String> entries = catalog.descriptors().stream().flatMap(item -> item.entries().stream()).sorted().toList();
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("executable_id", Map.of("type", "string", "enum", executableIds,
                "description", "Allow-listed executable group"));
        properties.put("entry_path", Map.of("type", "string", "enum", entries,
                "description", "Exact allow-listed packaged entry point"));
        properties.put("arguments", Map.of("type", "array", "items", Map.of("type", "string"),
                "maxItems", MAX_ARGUMENTS, "description", "Individual process arguments; no shell parsing"));
        properties.put("timeout_seconds", Map.of("type", "integer", "minimum", 1,
                "maximum", MAX_TIMEOUT_SECONDS, "description", "Optional execution timeout"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("executable_id", "entry_path"));
        schema.put("additionalProperties", false);
        ToolCard card = ToolCard.builder().id("swarm.external.run").name("run_external_script")
                .description("Run one packaged JiuwenSwarm skill script from the fixed catalog. "
                        + "The runtime never invokes a shell or downloads dependencies.")
                .inputParams(schema).build();
        return List.of(new LocalFunction(card, input -> run(context, input)));
    }

    private static Map<String, Object> run(SwarmToolContext context, Map<String, Object> input) {
        String executableId = text(input.get("executable_id"));
        String entryPath = text(input.get("entry_path"));
        try {
            List<String> arguments = arguments(input.get("arguments"));
            Duration timeout = timeout(input.get("timeout_seconds"));
            ExternalScriptRunner.ScriptResult result = context.scriptRunner().run(executableId, entryPath,
                    arguments, context.installationRoot(), timeout, Map.of());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("exit_code", result.exitCode());
            data.put("stdout", SensitiveDataFilter.sanitize(result.stdout()));
            data.put("stderr", SensitiveDataFilter.sanitize(result.stderr()));
            data.put("timed_out", result.timedOut());
            data.put("stdout_truncated", result.stdoutTruncated());
            data.put("stderr_truncated", result.stderrTruncated());
            return Map.of("success", !result.timedOut() && result.exitCode() == 0, "data", data);
        } catch (IOException | IllegalArgumentException error) {
            return Map.of("success", false, "error", Map.of(
                    "code", "EXTERNAL_SCRIPT_FAILED", "message", safeMessage(error)));
        }
    }

    private static List<String> arguments(Object value) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> raw) || raw.size() > MAX_ARGUMENTS) {
            throw new IllegalArgumentException("arguments must be an array with at most " + MAX_ARGUMENTS + " items");
        }
        List<String> result = new ArrayList<>(raw.size());
        for (Object item : raw) {
            String argument = String.valueOf(item);
            if (argument.length() > MAX_ARGUMENT_LENGTH || argument.indexOf('\u0000') >= 0) {
                throw new IllegalArgumentException("script argument is too long or contains NUL");
            }
            result.add(argument);
        }
        return List.copyOf(result);
    }

    private static Duration timeout(Object value) {
        if (value == null) {
            return null;
        }
        long seconds = value instanceof Number number ? number.longValue() : Long.parseLong(text(value));
        if (seconds < 1 || seconds > MAX_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException("timeout_seconds must be between 1 and " + MAX_TIMEOUT_SECONDS);
        }
        return Duration.ofSeconds(seconds);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String safeMessage(Exception error) {
        return error.getMessage() == null || error.getMessage().isBlank()
                ? "external script failed" : error.getMessage();
    }
}
