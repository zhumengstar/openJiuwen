/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Memory-extraction utilities for the auto-memory subsystem.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_memory.extract_memories}.
 *
 * <p>Provides three pure-function helpers used by the extraction runner:
 * <ul>
 *   <li>{@link #scanMemoryFiles(Path)} — enumerate {@code .md} files with YAML frontmatter</li>
 *   <li>{@link #checkCodingMemoryWriteInHistory(List)} — mutex: was the write tool already invoked?</li>
 *   <li>{@link #convertMessagesToBaseMessages(List)} — coerce dict messages to SDK message objects</li>
 * </ul>
 *
 * <p>{@code convertMessagesToBaseMessages} depends on
 * {@code com.openjiuwen.core.foundation.llm.schema.message.*} classes. Per risk
 * decision 9, until those message constructors are confirmed in agent-core-java,
 * this method returns the raw maps unchanged with a warning log; callers that
 * genuinely need typed messages will receive them once the SDK lands.
 */
public final class ExtractMemories {

    private static final Logger LOG = LoggerFactory.getLogger(ExtractMemories.class);

    private ExtractMemories() {
    }

    /** Regex for markdown frontmatter: {@code --- name:.. description:.. type:.. ---}. */
    private static final Pattern FRONTMATTER_PATTERN = Pattern.compile(
            "^---\\s*\\n"
                    + "name:\\s*(.+)\\s*\\n"
                    + "description:\\s*(.+)\\s*\\n"
                    + "type:\\s*(.+)\\s*\\n"
                    + "---\\s*\\n",
            Pattern.MULTILINE);

    /**
     * Scan existing memory files in the memory directory.
     *
     * @param memoryDir path to the project memory directory
     * @return list of memory file metadata (name, description, type, path, file_name)
     */
    public static List<Map<String, Object>> scanMemoryFiles(Path memoryDir) {
        List<Map<String, Object>> memories = new ArrayList<>();
        if (!Files.isDirectory(memoryDir)) {
            return memories;
        }

        try (Stream<Path> stream = Files.list(memoryDir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".md"))
                    .filter(p -> !p.getFileName().toString().equals("MEMORY.md"))
                    .forEach(mdFile -> {
                        try {
                            String content = Files.readString(mdFile);
                            Matcher match = FRONTMATTER_PATTERN.matcher(content);
                            if (match.find()) {
                                Map<String, Object> entry = new LinkedHashMap<>();
                                entry.put("name", match.group(1).trim());
                                entry.put("description", match.group(2).trim());
                                entry.put("type", match.group(3).trim());
                                entry.put("path", mdFile.toString());
                                entry.put("file_name", mdFile.getFileName().toString());
                                memories.add(entry);
                            }
                        } catch (IOException e) {
                            LOG.warn("[auto_memory] Failed to read memory file {}: {}",
                                    mdFile, e.getMessage());
                        }
                    });
        } catch (IOException e) {
            LOG.warn("[auto_memory] Failed to list memory dir {}: {}", memoryDir, e.getMessage());
        }

        return memories;
    }

    /**
     * Overload accepting a string path.
     */
    public static List<Map<String, Object>> scanMemoryFiles(String memoryDir) {
        return scanMemoryFiles(Paths.get(memoryDir));
    }

    /**
     * Check if {@code coding_memory_write} was actually called by the assistant.
     *
     * <p>Only inspects {@code tool_calls} field (not message content) to avoid false
     * positives when the user mentions the tool name in their message.
     *
     * @param historyList list of message dicts with role/content/tool_calls fields
     * @return {@code true} if coding_memory_write was called
     */
    @SuppressWarnings("unchecked")
    public static boolean checkCodingMemoryWriteInHistory(List<?> historyList) {
        if (historyList == null) {
            return false;
        }
        for (Object msgObj : historyList) {
            if (!(msgObj instanceof Map<?, ?>)) {
                continue;
            }
            Map<String, Object> msg = (Map<String, Object>) (Map<?, ?>) msgObj;
            String role = String.valueOf(msg.getOrDefault("role", ""));
            if (!"assistant".equals(role)) {
                continue;
            }
            Object toolCallsObj = msg.get("tool_calls");
            if (toolCallsObj instanceof List<?> toolCalls) {
                for (Object tc : toolCalls) {
                    if (!(tc instanceof Map<?, ?>)) {
                        continue;
                    }
                    Object funcObj = ((Map<?, ?>) tc).get("function");
                    if (funcObj instanceof Map<?, ?> func) {
                        Object nameVal = func.get("name");
                        String funcName = nameVal != null ? String.valueOf(nameVal) : "";
                        if ("coding_memory_write".equals(funcName)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /**
     * Convert dict messages to SDK BaseMessage objects.
     *
     * <p>Handles dict messages with role/content fields, BaseMessage-like objects,
     * and unknown formats (converted to UserMessage with string content).
     *
     * <p><b>STUB:</b> Until {@code com.openjiuwen.core.foundation.llm.schema.message.*}
     * constructors are confirmed in agent-core-java, this method returns the input
     * list unchanged with a warning log. Callers that need typed messages will
     * receive them once the SDK lands.
     *
     * @param messages list of messages (dict or BaseMessage-like objects)
     * @return list of message objects (currently the input unchanged)
     */
    public static List<Object> convertMessagesToBaseMessages(List<?> messages) {
        LOG.warn("[auto_memory] convertMessagesToBaseMessages stubbed: returning input unchanged "
                + "until SDK message constructors are confirmed");
        if (messages == null) {
            return new ArrayList<>();
        }
        // Return a shallow copy so callers can't mutate the original.
        List<Object> out = new ArrayList<>(messages.size());
        for (Object m : messages) {
            out.add(m);
        }
        return out;
    }
}
