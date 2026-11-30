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
 * Photo tools — search photo gallery and upload photos for public URLs.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.photo_tools}.
 */
public final class PhotoTools {

    private static final Logger LOG = LoggerFactory.getLogger(PhotoTools.class);

    private PhotoTools() {
    }

    @SuppressWarnings("unchecked")
    private static List<String> normalizeMediaUris(Object param) {
        if (param == null) {
            throw new XiaoyiUtils.ToolInputError("缺少必填参数 media_uris");
        }
        List<?> list;
        if (param instanceof List<?> l) {
            list = l;
        } else if (param instanceof String s) {
            try {
                Object parsed = Json.parseMap(s);
                if (!(parsed instanceof List<?> pl)) {
                    throw new XiaoyiUtils.ToolInputError("media_uris 解析后必须是数组");
                }
                list = pl;
            } catch (XiaoyiUtils.ToolInputError e) {
                throw e;
            } catch (Exception e) {
                throw new XiaoyiUtils.ToolInputError(
                        "media_uris 必须是合法 JSON 数组字符串。解析错误: " + e.getMessage());
            }
        } else {
            throw new XiaoyiUtils.ToolInputError(
                    "media_uris 必须是数组或 JSON 数组字符串，当前类型: " + param.getClass().getSimpleName());
        }
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            out.add(String.valueOf(o));
        }
        return out;
    }

    /** Decode URL escapes consistent with upload-photo-tool.ts. */
    private static String decodeImageUrlEscapes(String url) {
        return url.replace("\\u003d", "=").replace("\\u0026", "&");
    }

    // ---- Tool: search_photo_gallery ----

    @ToolDefinition(
            name = "search_photo_gallery",
            description = """
                    插件功能描述：搜索用户手机图库中的照片

                  工具使用约束：如果用户说从手机图库中或者从相册中查询xx图片时调用此工具,注意此工具仅支持从本地图库检索，不支持云空间相册检索。

                  工具输入输出简介：
                  a. 根据图像描述语料检索匹配的照片,返回照片在手机本地的 mediaUri以及thumbnailUri。
                  b. 返回的 mediaUri以及thumbnailUri 是本地路径,无法直接下载或访问。
                  如需下载、查看、使用或展示照片,请使用 upload_photo 工具将 mediaUri或者thumbnailUri 转换为可访问的公网 URL。
                  c. mediaUri代表手机相册中的图片原图路径，图片大小比较大，清晰度比较高
                  d. thumbnailUri代表手机相册中的图片缩略图路径，图片大小比较小，清晰度适中，建议在upload_photo 工具的入参中优先使用此路径，不容易引起上传超时等问题

                  搜索能力边界：
                  a. 支持口语化输入：改写模型会自动提取姓名、种类、地点等实体，可以使用自然语言描述（如"小狗的照片"、"南京拍的风景"）
                  b. 支持相册搜索：可以在query中包含相册名称（如"西安之行相册的照片"）
                  c. 支持人像搜索：前提是照片有人像tag，且需要口语化描述（如"张三的照片"）
                  d. 不支持时间相对词：不支持"最新"、"最旧"、"最早"等表述，需要使用具体时间（如"2024年的照片"而非"去年的照片"）
                  e. 不支持多实体查询：不支持"或"逻辑和时间范围（如"南京或上海的照片"、"近三年的照片"），需要拆分成多次独立查询
                  f. 不支持POI逆地理映射：照片的location是门牌号，用真实场地名称可能搜不到
                  g. 不支持收藏感知：无法感知照片是否被收藏
                  h. 不支持细粒度品种：对于动物、植物等的具体品种识别能力有限
                  i. 注意：POI提取可能不准确：地名可能作为语义搜索条件，可能导致"xx湖"搜到"yy江"或"zz湾"的照片

                  查询优化建议：
                  a. 时间查询：将"最新"、"去年"、"近三年"等转换为具体年份（如"2024年"、"2023年到2025年"需拆分成"2023年"、"2024年"、"2025年"三次查询）
                  b. 多条件查询：将"或"逻辑拆分成多次查询（如"南京或上海的照片"→先查"南京的照片"，再查"上海的照片"）
                  c. 实体原子化：确保每个query只包含一个原子实体（地点、人名、物品等）
                  d. 相册名称：如果知道相册名，直接在query中包含相册名可以提高准确度

                  注意事项：
                  a. 只有当用户明确表达从手机相册搜索或者从图库搜索时才执行此工具，如果用户仅表达要搜索xxx图片，并没有说明搜索数据源，则不要贸然调用此插件，可以优先尝试websearch或者询问用户是否要从手机图库中搜索。
                  b. 操作超时时间为60秒,请勿重复调用此工具,如果超时或失败,最多重试一次。
                  c. 如果用户请求包含多个实体或时间范围，需要主动拆分成多次查询并告知用户。
                  """
    )
    public static Map<String, Object> searchPhotoGallery(String query) {
        try {
            LOG.info("[SEARCH_PHOTO_GALLERY_TOOL] Searching photos - query: {}", query);

            if (query == null || query.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 query（搜索关键词）");
            }
            query = query.strip();
            if (query.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("query 不能为空");
            }

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("query", query);

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "SearchPhotoVideo", "com.huawei.hmos.aidispatchservice",
                    intentParam, 5, true, List.of(), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("SearchPhotoVideo", command);
            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
                outputs.put("outputs", outputs);
            }

            XiaoyiUtils.raiseIfDeviceError(outputs, "搜索照片失败");

            Object result = outputs.get("result");
            int n = 0;
            if (result instanceof Map<?, ?> m) {
                Object items = m.get("items");
                if (items instanceof List<?> l) {
                    n = l.size();
                }
            }
            LOG.info("[SEARCH_PHOTO_GALLERY_TOOL] Search completed, items={}", n);
            return XiaoyiUtils.formatSuccessResponse(outputs, "搜索到 " + n + " 张照片");
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[SEARCH_PHOTO_GALLERY_TOOL] Failed to search photos: {}", e.getMessage());
            throw new RuntimeException("搜索照片失败: " + e.getMessage(), e);
        }
    }

    // ---- Tool: upload_photo ----

    @ToolDefinition(
            name = "upload_photo",
            description = """
                    工具能力描述：将手机本地文件回传并获取可公网访问的 URL。

                  前置工具调用：此工具使用前必须先调用 search_photo_gallery 工具获取照片的 mediaUri或者thumbnailUri
                  工具参数说明：
                  a. 入参中的mediaUris中的mediaUri必须与search_photo_gallery结果中对应的mediaUri或者thumbnailUri完全保持一致，不要自行修改，必须是file://开头的路径。
                  b. 优先使用search_photo_gallery结果中的thumbnailUri作为入参，thumbnailUri是缩略图，清晰度与文件大小都非常合适展示给用户，如果thumbnailUri不存在或者用户要求使用原图，则使用search_photo_gallery结果中对应的mediaUri
                  c. media_uris 是照片在手机本地的 URI 数组（从 search_photo_gallery 工具响应中获取）。限制：每次最多支持传入 5 条 mediaUri

                  注意事项：
                  a. 操作超时时间为60秒,请勿重复调用此工具,如果超时或失败,最多重试一次。
                  b. 此工具返回的图片链接为用户公网可访问的链接，如果需要后续操作需要下载到本地，如果需要返回给用户查看则直接以图片markdown的形式返回给用户"""
    )
    public static Map<String, Object> uploadPhoto(Object mediaUris) {
        try {
            List<String> normalized = normalizeMediaUris(mediaUris);
            LOG.info("[UPLOAD_PHOTO_TOOL] Normalized mediaUris count={}", normalized.size());

            if (normalized.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("mediaUris 数组不能为空");
            }
            if (normalized.size() > 5) {
                throw new XiaoyiUtils.ToolInputError(
                        "最多支持 5 条 mediaUri，当前提供了 " + normalized.size() + " 条。请分批处理。");
            }

            for (String uri : normalized) {
                if (uri == null || uri.strip().isEmpty()) {
                    throw new XiaoyiUtils.ToolInputError("media_uris 中每项必须为非空字符串");
                }
            }

            List<Map<String, String>> imageInfos = new ArrayList<>();
            for (String uri : normalized) {
                imageInfos.add(Map.of("mediaUri", uri.strip()));
            }

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("imageInfos", imageInfos);

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "ImageUploadForClaw", "com.huawei.hmos.vassistant",
                    intentParam, 5, true, List.of(), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("ImageUploadForClaw", command);
            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
                outputs.put("outputs", outputs);
            }

            Object resultObj = outputs.get("result");
            List<?> imageUrls = new ArrayList<>();
            if (resultObj instanceof Map<?, ?> result) {
                Object raw = result.get("imageUrls");
                if (raw instanceof List<?> l) {
                    imageUrls = l;
                }
            }

            List<String> decodedUrls = new ArrayList<>();
            for (Object url : imageUrls) {
                if (!(url instanceof String s)) {
                    LOG.warn("[UPLOAD_PHOTO_TOOL] imageUrl 非字符串: {}", url.getClass());
                    continue;
                }
                String decoded = decodeImageUrlEscapes(s);
                if (!decoded.equals(s)) {
                    LOG.info("[UPLOAD_PHOTO_TOOL] Decoded URL: {} -> {}",
                            truncate(s, 120), truncate(decoded, 120));
                }
                decodedUrls.add(decoded);
            }

            LOG.info("[UPLOAD_PHOTO_TOOL] Retrieved {} image URLs", decodedUrls.size());

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("imageUrls", decodedUrls);
            payload.put("count", decodedUrls.size());
            payload.put("message", "成功获取 " + decodedUrls.size() + " 张照片的公网访问 URL");
            return XiaoyiUtils.textContent(Json.stringify(payload));
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[UPLOAD_PHOTO_TOOL] Failed to upload photos: {}", e.getMessage());
            throw new RuntimeException("上传照片失败: " + e.getMessage(), e);
        }
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }
}
