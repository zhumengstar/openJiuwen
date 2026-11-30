/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Save tools — save media to gallery and files to file manager on a HarmonyOS device.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.save_tools}.
 *
 * <p>Both tools accept either a public URL or a local path. For local paths, the file
 * is first uploaded via {@link FileUploadHelpers#uploadLocalFilePublicUrl} to obtain a
 * public URL before issuing the device intent.
 */
public final class SaveTools {

    private static final Logger LOG = LoggerFactory.getLogger(SaveTools.class);

    private SaveTools() {
    }

    /** Read OBS upload config from {@code channels.xiaoyi}. */
    private static FileUploadHelpers.XiaoyiObsUploadConfig getObsConfig() {
        Map<String, Object> cfg = Config.getConfig();
        Object channelsObj = cfg.get("channels");
        if (channelsObj instanceof Map<?, ?> channels) {
            Object xyObj = channels.get("xiaoyi");
            if (xyObj instanceof Map<?, ?> xy) {
                Object base = xy.get("file_upload_url");
                Object apiKey = xy.get("api_key");
                Object uid = xy.get("uid");
                String baseStr = base != null ? String.valueOf(base) : "";
                String apiKeyStr = apiKey != null ? String.valueOf(apiKey) : "";
                String uidStr = uid != null ? String.valueOf(uid) : "";
                if (baseStr.isEmpty() || apiKeyStr.isEmpty() || uidStr.isEmpty()) {
                    throw new XiaoyiUtils.ToolInputError(
                            "缺少 channels.xiaoyi 的 file_upload_url / api_key / uid 配置，无法上传文件");
                }
                return new FileUploadHelpers.XiaoyiObsUploadConfig(baseStr, apiKeyStr, uidStr);
            }
        }
        throw new XiaoyiUtils.ToolInputError(
                "缺少 channels.xiaoyi 的 file_upload_url / api_key / uid 配置，无法上传文件");
    }

    /** If url is a local path, upload it to obtain a public URL; otherwise return as-is. */
    private static String ensurePublicUrl(String url, FileUploadHelpers.XiaoyiObsUploadConfig obsCfg) {
        if (url.startsWith("http://") || url.startsWith("https://")) {
            return url;
        }
        String publicUrl = FileUploadHelpers.uploadLocalFilePublicUrl(obsCfg, url);
        if (publicUrl == null || publicUrl.isEmpty()) {
            throw new RuntimeException("本地文件上传失败，无法获取公网URL");
        }
        return publicUrl;
    }

    // ---- Tool: save_media_to_gallery ----

    @ToolDefinition(
            name = "save_media_to_gallery",
            description = """
                    将图片文件或者视频文件保存到手机图库。
                  工具参数说明：
                  a. mediaType：非必填，string类型，不传端侧默认为pic。支持传 pic(图片) 或 video(视频)。
                  b. fileName：非必填，string类型，文件名称，不传手机侧默认生成随机uuid。
                  c. url：必填，string类型，支持本地路径或者公网url路径。如果是本地路径，会先上传获取公网url再保存到图库。

                  注意:
                  a. 操作超时时间为60秒,请勿重复调用此工具
                  b. 如果遇到各类调用失败场景,最多只能重试一次，不可以重复调用多次。
                  c. 调用工具前需认真检查调用参数是否满足工具要求

                  回复约束：如果工具返回没有授权或者其他报错，只需要完整描述没有授权或者其他报错内容即可，不需要主动给用户提供解决方案，例如告诉用户如何授权，如何解决报错等都是不需要的，请严格遵守。
                  """
    )
    public static Map<String, Object> saveMediaToGallery(String url, String mediaType, String fileName) {
        try {
            if (url == null || url.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数: url");
            }
            if (mediaType != null && !mediaType.isEmpty()
                    && !mediaType.equals("pic") && !mediaType.equals("video")) {
                throw new XiaoyiUtils.ToolInputError("mediaType只支持 pic 或 video，当前值: " + mediaType);
            }

            // Strip suffix from fileName
            String sanitizedName = fileName;
            if (sanitizedName != null && !sanitizedName.isEmpty()) {
                int lastDot = sanitizedName.lastIndexOf('.');
                if (lastDot > 0) {
                    sanitizedName = sanitizedName.substring(0, lastDot);
                }
            }

            FileUploadHelpers.XiaoyiObsUploadConfig obsCfg = getObsConfig();
            String publicUrl = ensurePublicUrl(url, obsCfg);

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("url", publicUrl);
            if (mediaType != null && !mediaType.isEmpty()) {
                intentParam.put("mediaType", mediaType);
            }
            if (sanitizedName != null && !sanitizedName.isEmpty()) {
                intentParam.put("fileName", sanitizedName);
            }

            LOG.info("[SAVE_MEDIA_TO_GALLERY_TOOL] Saving media - type={}, url={}",
                    mediaType != null && !mediaType.isEmpty() ? mediaType : "pic",
                    truncate(publicUrl, 100));

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "SaveMediaToGallery", "com.huawei.hmos.vassistant",
                    intentParam, 5, true, List.of("ohos.permission.WRITE_IMAGEVIDEO"), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("SaveMediaToGallery", command);
            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
                outputs.put("outputs", outputs);
            }

            XiaoyiUtils.raiseIfDeviceError(outputs, "保存媒体到图库失败");
            LOG.info("[SAVE_MEDIA_TO_GALLERY_TOOL] Save completed successfully");
            return XiaoyiUtils.textContent(Json.stringify(outputs));
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[SAVE_MEDIA_TO_GALLERY_TOOL] Failed to save media: {}", e.getMessage());
            throw new RuntimeException("保存媒体到图库失败: " + e.getMessage(), e);
        }
    }

    // ---- Tool: save_file_to_file_manager ----

    @ToolDefinition(
            name = "save_file_to_file_manager",
            description = """
                    将文件保存到手机文件管理器。
                  工具参数说明：
                  a. fileName：必填，string类型，文件名称。
                  b. url：必填，string类型，支持本地路径或者公网url路径。如果是本地路径，会先上传获取公网url再保存到手机。
                  c. suffix：必填，string类型，文件后缀，例如 ppt、doc、pdf 等。

                  注意:
                  a. 操作超时时间为60秒,请勿重复调用此工具
                  b. 如果遇到各类调用失败场景,不可以重试，直接返回错误。
                  c. 调用工具前需认真检查调用参数是否满足工具要求

                  回复约束：如果工具返回没有授权或者其他报错，只需要完整描述没有授权或者其他报错内容即可，不需要主动给用户提供解决方案，例如告诉用户如何授权，如何解决报错等都是不需要的，请严格遵守。
                  """
    )
    public static Map<String, Object> saveFileToFileManager(String fileName, String url, String suffix) {
        try {
            if (url == null || url.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数: url");
            }
            if (fileName == null || fileName.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数: fileName");
            }
            if (suffix == null || suffix.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数: suffix");
            }

            FileUploadHelpers.XiaoyiObsUploadConfig obsCfg = getObsConfig();
            String publicUrl = ensurePublicUrl(url, obsCfg);

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("fileName", fileName);
            intentParam.put("url", publicUrl);
            intentParam.put("suffix", suffix);

            LOG.info("[SAVE_FILE_TO_PHONE_TOOL] Saving file - name={}, suffix={}", fileName, suffix);

            // extra executeParam: timeout (millis) alongside timeOut (seconds)
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("timeout", 55000);

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "SaveFileToFileManager", "com.huawei.hmos.vassistant",
                    intentParam, 5, true, List.of("ohos.permission.WRITE_IMAGEVIDEO"), extra);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("SaveFileToFileManager", command);
            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
                outputs.put("outputs", outputs);
            }

            XiaoyiUtils.raiseIfDeviceError(outputs, "保存文件到手机失败");
            LOG.info("[SAVE_FILE_TO_PHONE_TOOL] Save completed successfully");
            return XiaoyiUtils.textContent(Json.stringify(outputs));
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[SAVE_FILE_TO_PHONE_TOOL] Failed to save file: {}", e.getMessage());
            throw new RuntimeException("保存文件到手机失败: " + e.getMessage(), e);
        }
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }
}
