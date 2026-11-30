/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PushData persistence manager.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.pushdata_manager},
 * aligned with {@code xy_channel pushdata-manager.ts}. Stores push records in a JSON file.
 *
 * <p>The storage file lives at {@code ~/.openclaw/pushData.json} (expanded against the
 * user home directory). A maximum of {@value #MAX_PUSHDATA_ITEMS} records are retained;
 * older records are trimmed when the file is written.
 *
 * @since 0.2.5
 */
public final class PushdataManager {

    private static final Logger LOG = LoggerFactory.getLogger(PushdataManager.class);

    /** Path to the pushData JSON file, expanded under the user home directory. */
    private static final Path PUSHDATA_FILE =
            Paths.get(System.getProperty("user.home"), ".openclaw", "pushData.json");

    /** Maximum number of pushData items retained in the file. */
    static final int MAX_PUSHDATA_ITEMS = 1000;

    /** UTC+8 timezone (Beijing). */
    private static final ZoneId UTC8 = ZoneId.of("Asia/Shanghai");

    /** Output format: YYYYMMdd HHmmss. */
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd HHmmss");

    private PushdataManager() {
    }

    /**
     * Format the current Beijing time as {@code YYYYMMdd HHmmss}.
     */
    static String formatBeijingTime() {
        return ZonedDateTime.now(UTC8).format(FORMATTER);
    }

    /**
     * Ensure the parent directory of {@code filePath} exists.
     */
    private static void ensureDirectoryExists(Path filePath) {
        try {
            Path parent = filePath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (Exception e) {
            LOG.error("[PushDataManager] Failed to create directory for {}: {}", filePath, e.getMessage());
        }
    }

    /**
     * Read the pushData list from the file.
     *
     * <p>Returns an empty list if the file does not exist, is empty, or cannot be
     * parsed as a JSON array.
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> readPushdataList() {
        try {
            ensureDirectoryExists(PUSHDATA_FILE);
            if (!Files.exists(PUSHDATA_FILE)) {
                return new ArrayList<>();
            }
            String content = Files.readString(PUSHDATA_FILE, StandardCharsets.UTF_8);
            if (content.isBlank()) {
                return new ArrayList<>();
            }
            Object data = Json.MAPPER.readValue(content, Object.class);
            if (!(data instanceof List<?>)) {
                LOG.warn("[PushDataManager] pushData.json is not an array");
                return new ArrayList<>();
            }
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object item : (List<?>) data) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : m.entrySet()) {
                        entry.put(String.valueOf(e.getKey()), e.getValue());
                    }
                    result.add(entry);
                }
            }
            return result;
        } catch (Exception e) {
            LOG.error("[PushDataManager] Failed to read pushData: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * Write the pushData list to the file, trimming to the most recent
     * {@value #MAX_PUSHDATA_ITEMS} items.
     */
    private static void writePushdataList(List<Map<String, Object>> items) {
        try {
            ensureDirectoryExists(PUSHDATA_FILE);
            List<Map<String, Object>> limited = items;
            if (items.size() > MAX_PUSHDATA_ITEMS) {
                limited = new ArrayList<>(items.subList(items.size() - MAX_PUSHDATA_ITEMS, items.size()));
                LOG.info("[PushDataManager] Trimmed pushData list from {} to {} items",
                        items.size(), limited.size());
            }
            String json = Json.stringifyPretty(limited);
            Files.writeString(PUSHDATA_FILE, json, StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.error("[PushDataManager] Failed to write pushData: {}", e.getMessage());
            throw new RuntimeException("Failed to write pushData: " + e.getMessage(), e);
        }
    }

    /**
     * Save push data and return the {@code pushDataId}.
     *
     * @param dataDetail push content detail
     * @return the pushDataId (UUID)
     */
    public static String savePushData(String dataDetail) {
        String pushDataId = UUID.randomUUID().toString();
        String timeStr = formatBeijingTime();

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("pushDataId", pushDataId);
        item.put("dataDetail", dataDetail);
        item.put("time", timeStr);

        List<Map<String, Object>> items = readPushdataList();
        items.add(item);
        writePushdataList(items);

        LOG.info("[PushDataManager] Saved pushData: id={}, time={}, detail_len={}",
                pushDataId.length() >= 8 ? pushDataId.substring(0, 8) : pushDataId,
                timeStr, dataDetail == null ? 0 : dataDetail.length());
        return pushDataId;
    }

    /**
     * Whether a push item matches {@code keyword} (case-insensitive), checking the
     * {@code dataDetail} and {@code pushDataId} fields.
     */
    private static boolean matchPushItem(Map<String, Object> item, String keyword) {
        for (String field : new String[]{"dataDetail", "pushDataId"}) {
            Object value = item.get(field);
            String s = value == null ? "" : String.valueOf(value);
            if (s.toLowerCase().contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Search push data by keyword (fuzzy match, case-insensitive).
     *
     * @param keywords search keyword; {@code null}/empty returns all records
     * @return matching push data list
     */
    public static List<Map<String, Object>> searchPushData(String keywords) {
        List<Map<String, Object>> items = readPushdataList();

        if (keywords == null || keywords.isBlank()) {
            return items;
        }

        String lower = keywords.toLowerCase().trim();
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> item : items) {
            if (matchPushItem(item, lower)) {
                results.add(item);
            }
        }

        LOG.info("[PushDataManager] Search with keywords '{}': found {} items", keywords, results.size());
        return results;
    }

    /**
     * Return all push data records.
     */
    public static List<Map<String, Object>> getAllPushData() {
        List<Map<String, Object>> items = readPushdataList();
        LOG.info("[PushDataManager] Retrieved {} pushData items", items.size());
        return items;
    }

    /**
     * Clear all push data records.
     */
    public static void clearAllPushData() {
        writePushdataList(new ArrayList<>());
        LOG.info("[PushDataManager] Cleared all pushData");
    }
}
