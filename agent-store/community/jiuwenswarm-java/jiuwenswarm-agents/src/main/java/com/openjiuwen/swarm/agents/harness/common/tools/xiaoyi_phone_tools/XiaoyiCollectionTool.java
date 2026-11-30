/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Collection tools — query, add, and delete xiaoyi collection (小艺收藏) data.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.xiaoyi_collection_tool}.
 *
 * <p>Three tools are exposed, aligned with the {@code xy_channel} TypeScript tools:
 * <ul>
 *   <li>{@code query_collection} — search the user's saved public knowledge data</li>
 *   <li>{@code delete_collection} — delete previously saved collection data</li>
 *   <li>{@code add_collection} — add public knowledge data to the collection</li>
 * </ul>
 *
 * <p>When the {@code uri} of an add request is a local path, the tool uploads it
 * via {@link FileUploadHelpers} to obtain a public URL before sending the device
 * command.
 *
 * @since 0.2.5
 */
public final class XiaoyiCollectionTool {

    private static final Logger LOG = LoggerFactory.getLogger(XiaoyiCollectionTool.class);

    /** Bundle name for xiaoyi collection intents. */
    private static final String BUNDLE_NAME = "com.huawei.hmos.vassistant";

    /** Remote URL prefixes that need no upload. */
    private static final Set<String> REMOTE_PREFIXES = Set.of("http://", "https://", "file://");

    private XiaoyiCollectionTool() {
    }

    // ------------------------------------------------------------------
    // query_collection
    // ------------------------------------------------------------------

    /**
     * Query xiaoyi collection data.
     *
     * <p>Mirrors Python's {@code @tool query_collection}, aligned with
     * {@code xy_channel xiaoyi-collection-tool.ts}.
     *
     * @param queryAll whether to query all collections; defaults to {@code "true"}
     * @param query   query condition; required when {@code queryAll} is not {@code "true"}
     * @return content map with the device outputs JSON
     */
    @ToolDefinition(
            name = "query_collection",
            description = "检索用户在小艺收藏中记下来的公共知识数据，本技能支持查询用户收藏的"
                    + "公共知识数据，也可以根据特定语义化描述进行特定内容的检索，通过参数进行控制。"
                    + "本技能返回结果\n"
                    + "中，linkTitle是收藏内容的标题，description是对收藏内容的总结，label是收藏内容的标签，"
                    + "linkUrl是可以直接访问的原始内容链接。如果你认为某条数据对用户交互有用，可以通过\n"
                    + "linkUrl抓取更加丰富的原始数据。\n"
                    + "  注意:\n"
                    + "  a. 操作超时时间为60秒,请勿重复调用此工具\n"
                    + "  b. 如果遇到各类调用失败场景,最多只能重试一次，不可以重复调用多次。\n"
                    + "  c. 调用工具前需认真检查调用参数是否满足工具要求\n\n"
                    + "  回复约束：如果工具返回没有授权或者其他报错，只需要完整描述没有授权或者其他报错"
                    + "内容即可，不需要主动给用户提供解决方案，例如告诉用户如何授权，如何解决报错等都是"
                    + "不需要的，请严格遵守。\n  "
    )
    public static Map<String, Object> queryCollection(String queryAll, String query) {
        try {
            String queryAllArg = queryAll == null ? "true" : queryAll;
            LOG.info("[QUERY_COLLECTION_TOOL] Starting execution - queryAll={}, query={}", queryAllArg, query);

            if (!"true".equals(queryAllArg) && (query == null || query.isBlank())) {
                throw new XiaoyiUtils.ToolInputError("queryAll不为true时，query参数必填");
            }

            Map<String, Object> intentParam = new LinkedHashMap<>();
            if ("true".equals(queryAllArg)) {
                intentParam.put("queryAll", "true");
            } else {
                intentParam.put("queryAll", "false");
                intentParam.put("query", query);
            }

            Map<String, Object> command = buildCollectionCommand("QueryCollection", intentParam);

            Object outputs = XiaoyiUtils.executeDeviceCommand("QueryCollection", command);

            if (!(outputs instanceof Map)) {
                Map<String, Object> wrapped = new LinkedHashMap<>();
                wrapped.put("outputs", outputs);
                outputs = wrapped;
            }

            XiaoyiUtils.raiseIfDeviceError(outputs, "查询小艺收藏失败");

            LOG.info("[QUERY_COLLECTION_TOOL] Query completed successfully");

            return XiaoyiUtils.textContent(Json.stringify(outputs));
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[QUERY_COLLECTION_TOOL] Failed to query collection: {}", e.getMessage());
            throw new RuntimeException("查询小艺收藏失败: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // delete_collection
    // ------------------------------------------------------------------

    /**
     * Normalize the {@code itemIds} parameter into a list of strings.
     *
     * <p>Accepts a {@link List} or a JSON-array string.
     */
    @SuppressWarnings("unchecked")
    private static List<String> normalizeItemIds(Object param) {
        if (param == null) {
            throw new XiaoyiUtils.ToolInputError("缺少必填参数 itemIds");
        }
        if (param instanceof List<?> list) {
            List<String> result = new ArrayList<>();
            for (Object o : list) {
                result.add(o == null ? "" : String.valueOf(o));
            }
            return result;
        }
        if (param instanceof String s) {
            List<String> parsed;
            try {
                Object parsedObj = Json.MAPPER.readValue(s, Object.class);
                if (!(parsedObj instanceof List<?> list)) {
                    throw new XiaoyiUtils.ToolInputError(
                            "itemIds must be an array or a JSON string representing an array");
                }
                parsed = new ArrayList<>();
                for (Object o : list) {
                    parsed.add(o == null ? "" : String.valueOf(o));
                }
            } catch (XiaoyiUtils.ToolInputError e) {
                throw e;
            } catch (Exception e) {
                throw new XiaoyiUtils.ToolInputError(
                        "itemIds must be a valid JSON array string. Parse error: " + e.getMessage());
            }
            return parsed;
        }
        throw new XiaoyiUtils.ToolInputError(
                "itemIds must be an array or a JSON string, got " + param.getClass().getSimpleName());
    }

    /**
     * Delete xiaoyi collection data.
     *
     * <p>Mirrors Python's {@code @tool delete_collection}, aligned with
     * {@code xy_channel xiaoyi-delete-collection-tool.ts}.
     *
     * @param itemIds item IDs to delete; accepts an array or JSON-array string
     * @return content map with the device outputs JSON
     */
    @ToolDefinition(
            name = "delete_collection",
            description = "从小艺收藏中删除之前已保存的公共知识数据。任何用户希望删除已保存到"
                    + "个人\n"
                    + "知识库的数据都可以调用本技能。如果用户想更新之前的收藏数据，需要先query获取itemId\n"
                    + "然后再delete，最后执行Add，按照这个步骤完成收藏数据更新。\n"
                    + "  注意:\n"
                    + "  a. 操作超时时间为60秒,请勿重复调用此工具\n"
                    + "  b. 如果遇到各类调用失败场景,最多只能重试一次，不可以重复调用多次。\n"
                    + "  c. 调用工具前需认真检查调用参数是否满足工具要求\n\n"
                    + "  回复约束：如果工具返回没有授权或者其他报错，只需要完整描述没有授权或者其他报错"
                    + "内容即可，不需要主动给用户提供解决方案，例如告诉用户如何授权，如何解决报错等都是"
                    + "不需要的，请严格遵守。\n  "
    )
    public static Map<String, Object> deleteCollection(Object itemIds) {
        try {
            List<String> normalized = normalizeItemIds(itemIds);

            if (normalized.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("itemIds array cannot be empty");
            }

            LOG.info("[DELETE_COLLECTION_TOOL] Deleting {} collection item(s)", normalized.size());

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("itemIds", normalized);

            Map<String, Object> command = buildCollectionCommand("DeleteCollection", intentParam);

            Object outputs = XiaoyiUtils.executeDeviceCommand("DeleteCollection", command);

            if (!(outputs instanceof Map)) {
                Map<String, Object> wrapped = new LinkedHashMap<>();
                wrapped.put("outputs", outputs);
                outputs = wrapped;
            }

            XiaoyiUtils.raiseIfDeviceError(outputs, "删除小艺收藏失败");

            LOG.info("[DELETE_COLLECTION_TOOL] Delete completed successfully");

            return XiaoyiUtils.textContent(Json.stringify(outputs));
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[DELETE_COLLECTION_TOOL] Failed to delete collection: {}", e.getMessage());
            throw new RuntimeException("删除小艺收藏失败: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // add_collection
    // ------------------------------------------------------------------

    /**
     * Add xiaoyi collection data.
     *
     * <p>Mirrors Python's {@code @tool add_collection}, aligned with
     * {@code xy_channel xiaoyi-add-collection-tool.ts}.
     *
     * <p>When {@code uri} is a local path (not an {@code http(s)://} / {@code file://}
     * URL), it is uploaded to OBS via {@link FileUploadHelpers} to obtain a public
     * URL before sending the device command.
     *
     * @param dataType             data type: {@code HYPER_LINK}, {@code TEXT}, {@code IMAGE}, or {@code FILE}
     * @param content              link URL or text content (required for {@code HYPER_LINK}/{@code TEXT})
     * @param uri                  image or file URL (required for {@code IMAGE}/{@code FILE})
     * @param sourceAppBundleName  source app bundle identifier (optional)
     * @param title                file name (used for {@code FILE} type, optional)
     * @return content map with the device outputs JSON
     */
    @ToolDefinition(
            name = "add_collection",
            description = "向小艺收藏中添加公共知识数据，可以给用户提供个性化体验。任何用户"
                    + "希望\n"
                    + "保存到个人化知识库中的数据都可以调用本技能。不同类型的数据对应的数据要求如下：\n"
                    + "请求入参说明：\n"
                    + "● content:必填字段，数据类型为string，功能描述是该字段是用户添加收藏的链接url或"
                    + "文本原文。适用于HYPER_LINK和TEXT类型。\n"
                    + "● uri:必填字段，数据类型为string，功能描述是该字段是图片或文件的端存储地址链接。"
                    + "适用于IMAGE和FILE类型。\n"
                    + "● sourceAppBundleName:非必填字段，数据类型为string，功能描述是标识该数据的来源"
                    + "应用。\n"
                    + "● dataType:必填字段，数据类型为string，功能描述是标识数据类型。HYPER_LINK标识"
                    + "网页，TEXT标识文本，IMAGE标识图片，FILE标识文件。\n"
                    + "● title:非必填字段，数据类型为string，功能描述是标识文件类型数据的文件名称。"
                    + "适用于FILE类型。\n"
                    + "说明：如果dataType为HYPER_LINK或TEXT，则content字段必填且不能为空；如果dataType\n"
                    + "为IMAGE或FILE，则uri字段必填且不能为空。当用户希望收藏海报、截图等图片类数据时，"
                    + "请将数据以图片IMAGE的形式存入到小艺帮记；当用户希望收藏电子书、笔记、报告、素材、"
                    + "文档、合同、协议、简历、证书、报表、日志、安装包、压缩包等描述的文件时，请将数据"
                    + "以文件FILE的形式存入到小艺帮记。\n"
                    + "当你成功收藏这个数据到小艺帮记后，请在最后显示\"已成功把数据添加到[小艺帮记]"
                    + "(vassistant://voice/main?page=CollectionPage&jumpHomePageTab=myCollection)\"，\n"
                    + "  注意:\n"
                    + "  a. 操作超时时间为60秒,请勿重复调用此工具\n"
                    + "  b. 如果遇到各类调用失败场景,最多只能重试一次，不可以重复调用多次。\n"
                    + "  c. 调用工具前需认真检查调用参数是否满足工具要求\n\n"
                    + "  回复约束：如果工具返回没有授权或者其他报错，只需要完整描述没有授权或者其他报错"
                    + "内容即可，不需要主动给用户提供解决方案，例如告诉用户如何授权，如何解决报错等都是"
                    + "不需要的，请严格遵守。\n  "
    )
    public static Map<String, Object> addCollection(
            String dataType, String content, String uri,
            String sourceAppBundleName, String title) {
        try {
            Set<String> validTypes = Set.of("HYPER_LINK", "TEXT", "IMAGE", "FILE");
            if (dataType == null || !validTypes.contains(dataType)) {
                throw new XiaoyiUtils.ToolInputError(
                        "dataType必填且必须为 HYPER_LINK、TEXT、IMAGE、FILE 之一，当前值: " + dataType);
            }

            if (("HYPER_LINK".equals(dataType) || "TEXT".equals(dataType))
                    && (content == null || content.isBlank())) {
                throw new XiaoyiUtils.ToolInputError(
                        "dataType为" + dataType + "时，content字段必填且不能为空");
            }

            if (("IMAGE".equals(dataType) || "FILE".equals(dataType))
                    && (uri == null || uri.isBlank())) {
                throw new XiaoyiUtils.ToolInputError(
                        "dataType为" + dataType + "时，uri字段必填且不能为空");
            }

            LOG.info("[ADD_COLLECTION_TOOL] Adding collection - dataType={}", dataType);

            // If uri is a local path, upload it to obtain a public URL.
            String publicUri = uri;
            if (uri != null && !uri.isBlank() && !isRemoteUri(uri)) {
                FileUploadHelpers.XiaoyiObsUploadConfig obsCfg = getObsConfig();
                publicUri = FileUploadHelpers.uploadLocalFilePublicUrl(obsCfg, uri);
                if (publicUri == null || publicUri.isEmpty()) {
                    throw new RuntimeException("本地文件上传失败，无法获取公网URL");
                }
            }

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("dataType", dataType);
            if (content != null && !content.isBlank()) {
                intentParam.put("content", content);
            }
            if (publicUri != null && !publicUri.isBlank()) {
                intentParam.put("uri", publicUri);
            }
            if (sourceAppBundleName != null && !sourceAppBundleName.isBlank()) {
                intentParam.put("sourceAppBundleName", sourceAppBundleName);
            }
            if (title != null && !title.isBlank()) {
                intentParam.put("title", title);
            }

            Map<String, Object> command = buildCollectionCommand("AddCollection", intentParam);

            Object outputs = XiaoyiUtils.executeDeviceCommand("AddCollection", command);

            if (!(outputs instanceof Map)) {
                Map<String, Object> wrapped = new LinkedHashMap<>();
                wrapped.put("outputs", outputs);
                outputs = wrapped;
            }

            XiaoyiUtils.raiseIfDeviceError(outputs, "添加小艺收藏失败");

            LOG.info("[ADD_COLLECTION_TOOL] Add completed successfully");

            return XiaoyiUtils.textContent(Json.stringify(outputs));
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[ADD_COLLECTION_TOOL] Failed to add collection: {}", e.getMessage());
            throw new RuntimeException("添加小艺收藏失败: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Build a collection command with the vassistant bundle and OHOS_APP app type.
     */
    private static Map<String, Object> buildCollectionCommand(
            String intentName, Map<String, Object> intentParam) {
        Map<String, Object> executeParam = new LinkedHashMap<>();
        executeParam.put("executeMode", "background");
        executeParam.put("intentName", intentName);
        executeParam.put("bundleName", BUNDLE_NAME);
        executeParam.put("needUnlock", true);
        executeParam.put("actionResponse", true);
        executeParam.put("appType", "OHOS_APP");
        executeParam.put("timeOut", 5);
        executeParam.put("intentParam", intentParam);
        executeParam.put("permissionId", List.of());
        executeParam.put("achieveType", "INTENT");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("cardParam", new LinkedHashMap<>());
        payload.put("executeParam", executeParam);
        payload.put("responses", List.of(Map.of(
                "resultCode", "",
                "displayText", "",
                "ttsText", "")));
        payload.put("needUploadResult", true);
        payload.put("noHalfPage", false);
        payload.put("pageControlRelated", false);

        Map<String, Object> command = new LinkedHashMap<>();
        command.put("header", Map.of(
                "namespace", "Common",
                "name", "Action"));
        command.put("payload", payload);
        return command;
    }

    /**
     * Whether the given URI is already a remote URL ({@code http://}, {@code https://}, or {@code file://}).
     */
    private static boolean isRemoteUri(String uri) {
        for (String prefix : REMOTE_PREFIXES) {
            if (uri.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Read the OBS upload config from {@code channels.xiaoyi} in the config file.
     */
    private static FileUploadHelpers.XiaoyiObsUploadConfig getObsConfig() {
        Map<String, Object> cfg = Config.getConfig();
        Object channelsObj = cfg.get("channels");
        Map<String, Object> xy = new LinkedHashMap<>();
        if (channelsObj instanceof Map<?, ?> channels) {
            Object xyObj = channels.get("xiaoyi");
            if (xyObj instanceof Map<?, ?> m) {
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    xy.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
        }
        String base = strOr(xy.get("file_upload_url"), "");
        String apiKey = strOr(xy.get("api_key"), "");
        Object uidObj = xy.get("uid");
        String uid = uidObj == null ? "" : String.valueOf(uidObj);
        if (base.isEmpty() || apiKey.isEmpty() || uid.isEmpty()) {
            throw new XiaoyiUtils.ToolInputError(
                    "缺少 channels.xiaoyi 的 file_upload_url / api_key / uid 配置");
        }
        return new FileUploadHelpers.XiaoyiObsUploadConfig(base, apiKey, uid);
    }

    private static String strOr(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String s = String.valueOf(value);
        return s.isEmpty() ? fallback : s;
    }
}
