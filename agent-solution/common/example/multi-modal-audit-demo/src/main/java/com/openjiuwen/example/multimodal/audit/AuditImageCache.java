/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

/**
 * 图片预处理共享缓存：读取本地图片 → 等比缩放压缩 → base64 data URI，按路径全局缓存。
 *
 * <p>pipeline 启动时调用 {@link #preload(List)} 预加载一次，
 * 三个视觉子 agent（分类/合规/相关性）的 LoadImagesTool 共享同一份压缩结果，
 * 避免每个子 agent 重复执行读盘+压缩+编码。</p>
 *
 * <p>说明：图片以 multimodal 消息进入各子 agent 独立的对话上下文，
 * 模型侧的 image token 按各自调用分别计入，本缓存只省去重复的文件 IO 与压缩计算。</p>
 *
 * @since 2026-09-07
 */
public final class AuditImageCache {
    private static final Logger LOG = LoggerFactory.getLogger(AuditImageCache.class);

    private static final long MAX_BYTES_PER_IMAGE = 10L * 1024 * 1024; // 10MB（base64 单张图片上限，保守取值）
    private static final int MAX_EDGE_PX = 1024; // 图片最长边像素上限，超过则等比缩放
    private static final float JPEG_QUALITY = 0.85f; // JPEG 压缩质量

    /** 路径（规范化绝对路径）→ 压缩后的 data URI */
    private static final Map<String, String> DATA_URLS = new ConcurrentHashMap<>();

    private AuditImageCache() {
    }

    /**
     * 预加载图片列表：逐张压缩并写入缓存。单张失败仅告警，不中断流程
     * （后续子 agent 调用 load_images 时会走正常加载路径并暴露具体错误）。
     *
     * @param paths 图片路径列表
     */
    public static void preload(List<String> paths) {
        if (paths == null) {
            return;
        }
        long start = System.currentTimeMillis();
        int ok = 0;
        for (String path : paths) {
            try {
                dataUrl(path);
                ok++;
            } catch (IOException e) {
                LOG.warn("[IMAGE_CACHE] preload failed for {}, reason={} (will retry on sub-agent load)", path,
                        e.getMessage());
            }
        }
        LOG.info("[IMAGE_CACHE] preload finished {}/{} images, cost={}ms", ok, paths.size(),
                System.currentTimeMillis() - start);
    }

    /**
     * 获取图片的 data URI（带缓存）：HTTP URL 原样返回；本地路径首次访问时压缩并缓存。
     *
     * @param pathOrUrl 图片路径或URL
     * @return data URI（HTTP URL原样返回）
     * @throws IOException 图片读取或压缩失败时抛出
     */
    public static String dataUrl(String pathOrUrl) throws IOException {
        if (isHttpUrl(pathOrUrl)) {
            // HTTP URL直接传给模型，由模型服务端拉取
            return pathOrUrl;
        }
        Path filePath = Path.of(pathOrUrl).toAbsolutePath().normalize();
        String key = filePath.toString();
        String cached = DATA_URLS.get(key);
        if (cached != null) {
            LOG.info("[IMAGE_CACHE] cache hit {}", filePath.getFileName());
            return cached;
        }
        ImagePayload payload = compress(filePath);
        String dataUrl = "data:" + payload.mime() + ";base64,"
                + Base64.getEncoder().encodeToString(payload.data());
        DATA_URLS.put(key, dataUrl);
        return dataUrl;
    }

    /** 压缩产物：mime 必须与 data 实际格式一致（压缩路径恒为 JPEG，回退原始字节时为原格式） */
    private record ImagePayload(String mime, byte[] data) {
    }

    /**
     * 压缩指定路径的图片。
     *
     * @param filePath 图片文件路径
     * @return 压缩产物（压缩失败时回退原始字节）
     * @throws IOException 文件不存在、超限或读取失败时抛出
     */
    private static ImagePayload compress(Path filePath) throws IOException {
        if (!Files.exists(filePath) || !Files.isRegularFile(filePath)) {
            throw new FileNotFoundException("文件不存在或不是常规文件");
        }
        long size = Files.size(filePath);
        if (size > MAX_BYTES_PER_IMAGE) {
            throw new IllegalArgumentException(
                    "文件大小" + (size / 1024 / 1024) + "MB超过上限" + (MAX_BYTES_PER_IMAGE / 1024 / 1024) + "MB");
        }
        byte[] bytes = Files.readAllBytes(filePath);
        try {
            byte[] payload = compressToJpeg(bytes);
            LOG.info("[IMAGE_CACHE] compress ok {} original={}KB -> compressed={}KB",
                    filePath.getFileName(), bytes.length / 1024, payload.length / 1024);
            return new ImagePayload("image/jpeg", payload);
        } catch (IOException | IllegalArgumentException e) {
            LOG.info("[IMAGE_CACHE] compress failed (fallback to original) {} original={}KB, reason={}",
                    filePath.getFileName(), bytes.length / 1024, e.getMessage());
            return new ImagePayload(mimeOf(filePath), bytes);
        }
    }

    /**
     * 将图片字节压缩为JPEG格式。
     *
     * @param original 原始图片字节
     * @return 压缩后的JPEG字节
     * @throws IOException 图片解码或编码失败时抛出
     */
    private static byte[] compressToJpeg(byte[] original) throws IOException {
        BufferedImage src = ImageIO.read(new ByteArrayInputStream(original));
        if (src == null) {
            throw new IllegalArgumentException("无法解码图片数据");
        }
        int width = src.getWidth();
        int height = src.getHeight();
        int longest = Math.max(width, height);
        int targetWidth = width;
        int targetHeight = height;
        if (longest > MAX_EDGE_PX) {
            // 整数等比缩放：先乘后除，避免浮点精度问题
            targetWidth = Math.max(1, width * MAX_EDGE_PX / longest);
            targetHeight = Math.max(1, height * MAX_EDGE_PX / longest);
        }
        BufferedImage rgb = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = rgb.createGraphics();
        graphics.setColor(Color.WHITE);
        graphics.fillRect(0, 0, targetWidth, targetHeight);
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        graphics.drawImage(src, 0, 0, targetWidth, targetHeight, null);
        graphics.dispose();

        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ImageWriteParam param = writer.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(JPEG_QUALITY);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            writer.write(null, new IIOImage(rgb, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    private static boolean isHttpUrl(String value) {
        String lower = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    private static String mimeOf(Path filePath) {
        String fileName = filePath.getFileName().toString();
        String guess = URLConnection.guessContentTypeFromName(fileName);
        if (guess != null && guess.startsWith("image/")) {
            return guess;
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        if (lower.endsWith(".bmp")) {
            return "image/bmp";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        return "image/png";
    }
}
