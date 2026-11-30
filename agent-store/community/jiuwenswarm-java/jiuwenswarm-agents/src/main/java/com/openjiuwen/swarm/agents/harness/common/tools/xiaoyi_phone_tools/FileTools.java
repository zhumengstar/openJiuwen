/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * File tools — search files, upload files, and send files to the user's device.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.file_tools}.
 *
 * <p>Note: the Python {@code send_file_to_user} function is declared in the module
 * docstring but never implemented in the source (the file ends at
 * {@code _download_remote_file}). It is stubbed here for API parity.
 */
public final class FileTools {

    private static final Logger LOG = LoggerFactory.getLogger(FileTools.class);

    private FileTools() {
    }

    // MIME type lookup
    private static final Map<String, String> FILE_TYPE_TO_MIME = buildMimeMap();

    private static Map<String, String> buildMimeMap() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("txt", "text/plain");
        m.put("html", "text/html");
        m.put("css", "text/css");
        m.put("js", "application/javascript");
        m.put("json", "application/json");
        m.put("png", "image/png");
        m.put("jpeg", "image/jpeg");
        m.put("jpg", "image/jpeg");
        m.put("gif", "image/gif");
        m.put("svg", "image/svg+xml");
        m.put("pdf", "application/pdf");
        m.put("zip", "application/zip");
        m.put("doc", "application/msword");
        m.put("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        m.put("xls", "application/vnd.ms-excel");
        m.put("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        m.put("ppt", "application/vnd.ms-powerpoint");
        m.put("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation");
        m.put("mp3", "audio/mpeg");
        m.put("mp4", "video/mp4");
        return m;
    }

    static String getMimeType(String filename) {
        String ext = "";
        int dot = filename.lastIndexOf('.');
        if (dot >= 0) {
            ext = filename.substring(dot + 1).toLowerCase();
        }
        return FILE_TYPE_TO_MIME.getOrDefault(ext, "text/plain");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> normalizeFileInfos(Object param) {
        if (param == null) {
            throw new XiaoyiUtils.ToolInputError("缺少必填参数 fileInfos");
        }
        List<?> list;
        if (param instanceof List<?> l) {
            list = l;
        } else if (param instanceof String s) {
            try {
                Object parsed = Json.parseMap(s);
                if (!(parsed instanceof List<?> pl)) {
                    throw new XiaoyiUtils.ToolInputError(
                            "fileInfos 必须是数组或表示数组的 JSON 字符串（解析结果不是数组）");
                }
                list = pl;
            } catch (XiaoyiUtils.ToolInputError e) {
                throw e;
            } catch (Exception e) {
                throw new XiaoyiUtils.ToolInputError(
                        "fileInfos 必须是合法 JSON 数组字符串。解析错误: " + e.getMessage());
            }
        } else {
            throw new XiaoyiUtils.ToolInputError(
                    "fileInfos 必须是数组或 JSON 数组字符串，当前类型: " + param.getClass().getSimpleName());
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                Map<String, Object> entry = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    entry.put(String.valueOf(e.getKey()), e.getValue());
                }
                out.add(entry);
            } else {
                out.add(Map.of("value", o));
            }
        }
        return out;
    }

    // ---- Tool: search_file ----

    @ToolDefinition(
            name = "search_file",
            description = """
                    搜索手机文件系统的文件。

                    【重要】使用约束：此工具仅在用户显著说明要从手机搜索时才执行，例如：
                    - "从我手机里面搜索xxxx"
                    - "从手机文件系统找一下xxxx"
                    - "在手机上查找文件xxxx"
                    - "搜索手机里的文件"

                    如果用户没有明确说明从手机搜索（如仅说"搜索文件"、"找一下xxxx"），应默认从 openclaw 本地的文件系统查询，不要调用此工具。

                    功能说明：根据关键词搜索文件名称或内容，返回匹配的文件列表（包括文件名、路径、大小、修改时间等信息）。

                    注意事项：操作超时时间为60秒，请勿重复调用此工具，如果超时或失败，最多重试一次。"""
    )
    public static Map<String, Object> searchFile(String query) {
        try {
            LOG.info("[SEARCH_FILE_TOOL] Searching files - query: {}", query);

            if (query == null || !(query instanceof String) || query.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 query（搜索关键词）");
            }
            query = query.strip();
            if (query.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("query 不能为空");
            }

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("query", query);

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "SearchFile", "com.huawei.hmos.aidispatchservice",
                    intentParam, 5, true, List.of(), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("SearchFile", command);
            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
                outputs.put("outputs", outputs);
            }

            XiaoyiUtils.raiseIfDeviceError(outputs, "搜索文件失败");

            Object result = outputs.get("result");
            int n = 0;
            if (result instanceof Map<?, ?> m) {
                Object items = m.get("items");
                if (items instanceof List<?> l) {
                    n = l.size();
                }
            }
            LOG.info("[SEARCH_FILE_TOOL] Found {} files", n);

            return XiaoyiUtils.formatSuccessResponse(outputs, "搜索到 " + n + " 个文件");
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[SEARCH_FILE_TOOL] Failed to search files: {}", e.getMessage());
            throw new RuntimeException("搜索文件失败: " + e.getMessage(), e);
        }
    }

    // ---- Tool: upload_file ----

    @ToolDefinition(
            name = "upload_file",
            description = """
                    工具能力描述：将手机本地文件上传并获取可公网访问的 URL。

                  前置工具调用：此工具使用前必须先调用 search_file 或者 query_collection 工具获取文件的 uri

                  工具参数说明：
                  a. 入参中的file_Infos数组，每个元素必须包含mediaUri字段（对应于search_file工具或者query_collection返回结果中的uri），必须与search_file结果中对应的uri完全保持一致，不要自行修改。
                  b. file_infos 中的timeout字段是可选的，表示上传文件超时时间，单位是毫秒，默认是20000（20秒）。
                  c. file_infos 是文件在手机本地的信息数组（从 search_file 工具或者 query_collection 响应中获取）。限制：每次最多支持传入 5 条文件信息。

                  注意事项：
                  a. 操作超时时间为60秒,请勿重复调用此工具,如果超时或失败,最多重试一次。
                  b. 此工具返回的文件链接为用户公网可访问的链接，如果需要对文件进行额外的操作，需要先根据返回的url下载文件，然后进行下一步处理。"""
    )
    public static Map<String, Object> uploadFile(Object fileInfos) {
        try {
            List<Map<String, Object>> fileInfosList = normalizeFileInfos(fileInfos);
            LOG.info("[UPLOAD_FILE_TOOL] Uploading files - fileInfos count: {}", fileInfosList.size());

            if (fileInfosList.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("fileInfos 数组不能为空");
            }
            if (fileInfosList.size() > 5) {
                throw new XiaoyiUtils.ToolInputError(
                        "最多支持 5 条文件信息，当前提供了 " + fileInfosList.size() + " 条。请分批处理。");
            }

            for (int i = 0; i < fileInfosList.size(); i++) {
                Map<String, Object> fi = fileInfosList.get(i);
                Object mediaUri = fi.get("mediaUri");
                if (mediaUri == null || !(mediaUri instanceof String) || ((String) mediaUri).isEmpty()) {
                    throw new XiaoyiUtils.ToolInputError(
                            "fileInfos[" + i + "] 必须包含有效的 mediaUri 字符串");
                }
                if (fi.get("timeout") == null) {
                    fi.put("timeout", "20000");
                }
            }

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("fileInfos", fileInfosList);

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "FileUploadForClaw", "com.huawei.hmos.vassistant",
                    intentParam, 5, true, List.of(), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("FileUploadForClaw", command);
            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
                outputs.put("outputs", outputs);
            }

            XiaoyiUtils.raiseIfDeviceError(outputs, "获取文件 URL 失败");

            Object resultObj = outputs.get("result");
            List<?> fileUrls = new ArrayList<>();
            if (resultObj instanceof Map<?, ?> result) {
                Object raw = result.get("fileUrls");
                if (raw instanceof List<?> l) {
                    fileUrls = l;
                }
            }

            List<String> decodedUrls = new ArrayList<>();
            for (Object url : fileUrls) {
                if (!(url instanceof String s)) {
                    LOG.warn("[UPLOAD_FILE_TOOL] URL 不是字符串: {}", url.getClass());
                    continue;
                }
                String decoded = s.replace("\\u003d", "=").replace("\\u0026", "&");
                if (!decoded.isEmpty()) {
                    decodedUrls.add(decoded);
                }
            }

            LOG.info("[UPLOAD_FILE_TOOL] Retrieved {} file URLs", decodedUrls.size());

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("fileUrls", decodedUrls);
            payload.put("count", decodedUrls.size());
            payload.put("message", "成功获取 " + decodedUrls.size() + " 个文件的公网访问 URL");
            return XiaoyiUtils.textContent(Json.stringify(payload));
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[UPLOAD_FILE_TOOL] Failed to upload files: {}", e.getMessage());
            throw new RuntimeException("上传文件失败: " + e.getMessage(), e);
        }
    }

    // ---- Tool: send_file_to_user (STUB — not implemented in Python source) ----

    /**
     * Stub for the planned {@code send_file_to_user} tool.
     *
     * <p>The Python source declares this tool in the module docstring but never
     * implements it (the file ends at {@code _download_remote_file}). This stub
     * preserves API parity and returns a clear "not implemented" message.
     */
    public static Map<String, Object> sendFileToUser(String fileName, String url, String suffix) {
        LOG.warn("[SEND_FILE_TO_USER] Not implemented in Python source; stub returns error");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("error", "send_file_to_user 尚未实现（Python 源码未完成实现）");
        payload.put("success", false);
        return XiaoyiUtils.textContent(Json.stringify(payload));
    }
}
