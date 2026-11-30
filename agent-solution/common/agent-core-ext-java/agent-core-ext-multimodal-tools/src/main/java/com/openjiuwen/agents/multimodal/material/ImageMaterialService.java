/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.material;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.ObservationToolConfig;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Iterator;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;

/**
 * Resolves image sources into immutable original material.
 *
 * <p>Supported sources are asset references ({@code asset:<id>}), data URLs,
 * http(s) URLs and local filesystem paths. Source types are decided by explicit
 * prefixes, never by guessing from file name extensions. The content digest fixes
 * the version; the same bytes always resolve to the same asset.</p>
 *
 * @since 0.1.3
 */
public final class ImageMaterialService {
    private static final String ASSET_PREFIX = "asset:";
    private static final String DATA_PREFIX = "data:";
    private static final String HTTP_PREFIX = "http://";
    private static final String HTTPS_PREFIX = "https://";
    private static final int CONNECT_TIMEOUT_MILLIS = 5_000;
    private static final int READ_TIMEOUT_MILLIS = 15_000;
    private static final int DOWNLOAD_BUFFER_BYTES = 8_192;
    private static final int ASSET_ID_BODY_LENGTH = 16;
    private static final int ORIENTATION_SWAP_THRESHOLD = 5;

    private final ObservationToolConfig config;
    private final ImageAssetStore store;

    /**
     * Create the service.
     *
     * @param config resource limits
     * @param store  shared asset store
     */
    public ImageMaterialService(ObservationToolConfig config, ImageAssetStore store) {
        this.config = config;
        this.store = store;
    }

    /**
     * Resolve a source string into material with its current transform chain.
     *
     * @param source asset reference, data URL, http(s) URL or local path
     * @return material reference for further processing
     * @throws ImageMaterialException with a structured reason when resolution fails
     */
    public MaterialRef resolve(String source) throws ImageMaterialException {
        String normalized = source == null ? "" : source.trim();
        if (normalized.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "resolve", "source 不能为空");
        }
        if (normalized.startsWith(ASSET_PREFIX)) {
            return resolveAsset(normalized.substring(ASSET_PREFIX.length()).trim());
        }
        ResolvedImage image = inspect(loadRaw(normalized));
        ResolvedImage cached = store.getOriginal(image.assetId());
        if (cached != null) {
            return MaterialRef.ofOriginal(cached, true);
        }
        store.putOriginal(image);
        return MaterialRef.ofOriginal(image, false);
    }

    /**
     * Inspect raw bytes and store them as an original asset when new.
     *
     * @param raw raw image bytes
     * @return the resolved original, or the already cached identical original
     * @throws ImageMaterialException with a structured reason when inspection fails
     */
    public ResolvedImage ingest(byte[] raw) throws ImageMaterialException {
        ResolvedImage image = inspect(raw);
        ResolvedImage cached = store.getOriginal(image.assetId());
        if (cached != null) {
            return cached;
        }
        store.putOriginal(image);
        return image;
    }

    /**
     * Inspect raw bytes without storing them.
     *
     * @param raw raw image bytes
     * @return resolved original material
     * @throws ImageMaterialException with a structured reason when the bytes are not a readable image
     */
    public ResolvedImage inspect(byte[] raw) throws ImageMaterialException {
        if (raw == null || raw.length == 0) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_LOAD_FAILED, "decode", "图片字节为空");
        }
        String format = sniffFormat(raw);
        int[] dimensions = readDimensions(raw, format);
        checkPixelBudget(dimensions);
        int orientation = "jpeg".equals(format) ? ExifOrientation.read(raw) : 1;
        boolean isSwapped = orientation >= ORIENTATION_SWAP_THRESHOLD;
        BufferedImage decoded = decodeOrThrow(raw);
        String version = sha256Hex(raw);
        String assetId = "img-" + version.substring(0, ASSET_ID_BODY_LENGTH);
        return new ResolvedImage(assetId, version, raw.clone(), format, isSwapped ? dimensions[1] : dimensions[0],
                isSwapped ? dimensions[0] : dimensions[1], decoded.getColorModel().hasAlpha(), orientation);
    }

    /**
     * Resolve an {@code asset:} reference to its original and chain.
     *
     * @param assetId referenced asset identifier
     * @return material reference for further processing
     * @throws ImageMaterialException with {@code SOURCE_UNRESOLVED} when the asset
     *         or the original behind a derived asset left the cache
     */
    private MaterialRef resolveAsset(String assetId) throws ImageMaterialException {
        if (assetId.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "resolve", "asset 引用缺少标识");
        }
        ResolvedImage original = store.getOriginal(assetId);
        if (original != null) {
            return MaterialRef.ofOriginal(original, true);
        }
        ImageAsset derived = store.getDerived(assetId);
        if (derived == null) {
            throw new ImageMaterialException(MaterialReasons.SOURCE_UNRESOLVED, "resolve", "资产不存在: " + assetId);
        }
        ResolvedImage origin = store.getOriginal(derived.originalAssetId());
        if (origin == null) {
            throw new ImageMaterialException(MaterialReasons.SOURCE_UNRESOLVED, "resolve",
                    "原图已退出缓存，请使用原始 source 重新加载: " + derived.originalAssetId());
        }
        return MaterialRef.ofDerived(origin, derived);
    }

    /**
     * Load raw bytes from a data URL, http(s) URL or local path.
     *
     * @param source normalized source string
     * @return raw image bytes
     * @throws ImageMaterialException with {@code IMAGE_LOAD_FAILED} or
     *         {@code CONTENT_LIMIT_EXCEEDED} when loading fails
     */
    private byte[] loadRaw(String source) throws ImageMaterialException {
        try {
            if (source.startsWith(DATA_PREFIX)) {
                return decodeDataUrl(source);
            }
            if (source.startsWith(HTTP_PREFIX) || source.startsWith(HTTPS_PREFIX)) {
                return download(source);
            }
            return readLocalFile(source);
        } catch (IOException | IllegalArgumentException ex) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_LOAD_FAILED, "load", "加载图片来源失败: " + ex.getMessage(),
                    ex);
        }
    }

    /**
     * Read and size check a local file.
     *
     * @param path local filesystem path
     * @return raw file bytes
     * @throws IOException              when reading fails
     * @throws ImageMaterialException   when the file exceeds the local byte budget
     */
    private byte[] readLocalFile(String path) throws IOException, ImageMaterialException {
        Path file;
        try {
            file = Paths.get(path);
        } catch (InvalidPathException ex) {
            throw new IOException("非法路径: " + path, ex);
        }
        if (!Files.isRegularFile(file)) {
            throw new IOException("文件不存在: " + path);
        }
        long size = Files.size(file);
        if (size > config.maxLocalFileBytes()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_LIMIT_EXCEEDED, "load",
                    "本地文件超过上限 " + config.maxLocalFileBytes() + " 字节, 实际 " + size);
        }
        return Files.readAllBytes(file);
    }

    /**
     * Download an http(s) source with an enforced byte budget.
     *
     * @param url http or https URL
     * @return raw response bytes
     * @throws IOException              when the request fails or the status is not 200
     * @throws ImageMaterialException   when the response exceeds the download budget
     */
    private byte[] download(String url) throws IOException, ImageMaterialException {
        URLConnection opened = URI.create(url).toURL().openConnection();
        if (!(opened instanceof HttpURLConnection connection)) {
            throw new IOException("非 HTTP(S) 连接: " + url);
        }
        connection.setConnectTimeout(CONNECT_TIMEOUT_MILLIS);
        connection.setReadTimeout(READ_TIMEOUT_MILLIS);
        connection.setInstanceFollowRedirects(true);
        try {
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + status + " 下载失败: " + url);
            }
            return readCapped(connection.getInputStream(), config.maxDownloadBytes());
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Read a stream fully while enforcing a byte cap.
     *
     * @param input     stream to drain
     * @param maxBytes  byte budget
     * @return the bytes read
     * @throws IOException              when reading fails
     * @throws ImageMaterialException   when the budget is exceeded
     */
    private byte[] readCapped(InputStream input, long maxBytes) throws IOException, ImageMaterialException {
        try (InputStream in = input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[DOWNLOAD_BUFFER_BYTES];
            long total = 0L;
            int read = in.read(buffer);
            while (read > 0) {
                total += read;
                if (total > maxBytes) {
                    throw new ImageMaterialException(MaterialReasons.CONTENT_LIMIT_EXCEEDED, "load",
                            "下载内容超过上限 " + maxBytes + " 字节");
                }
                out.write(buffer, 0, read);
                read = in.read(buffer);
            }
            return out.toByteArray();
        }
    }

    /**
     * Decode a base64 data URL payload.
     *
     * @param url data URL string
     * @return raw decoded bytes
     * @throws IOException              when the URL is malformed
     * @throws ImageMaterialException   when the payload exceeds the download budget
     */
    private byte[] decodeDataUrl(String url) throws IOException, ImageMaterialException {
        int comma = url.indexOf(',');
        if (comma < 0 || !url.substring(0, comma).contains(";base64")) {
            throw new IOException("非法 data URL, 需要 data:<mime>;base64,<payload> 形态");
        }
        byte[] raw = Base64.getDecoder().decode(url.substring(comma + 1).trim());
        if (raw.length > config.maxDownloadBytes()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_LIMIT_EXCEEDED, "load",
                    "data URL 载荷超过上限 " + config.maxDownloadBytes() + " 字节");
        }
        return raw;
    }

    /**
     * Detect the image format with the registered ImageIO readers.
     *
     * @param raw raw image bytes
     * @return normalized format name such as {@code jpeg} or {@code png}
     * @throws ImageMaterialException with {@code IMAGE_LOAD_FAILED} when no reader matches
     */
    private String sniffFormat(byte[] raw) throws ImageMaterialException {
        try (MemoryCacheImageInputStream stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(raw))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) {
                throw new ImageMaterialException(MaterialReasons.IMAGE_LOAD_FAILED, "decode", "不支持或已损坏的图片格式");
            }
            return readers.next().getFormatName().toLowerCase();
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_LOAD_FAILED, "decode",
                    "读取图片格式失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * Read the stored pixel dimensions without decoding the full image.
     *
     * @param raw    raw image bytes
     * @param format detected format name
     * @return two element array with width and height
     * @throws ImageMaterialException with {@code IMAGE_LOAD_FAILED} when the header is unreadable
     */
    private int[] readDimensions(byte[] raw, String format) throws ImageMaterialException {
        try (MemoryCacheImageInputStream stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(raw))) {
            ImageReader reader = ImageIO.getImageReadersByFormatName(format).next();
            try {
                reader.setInput(stream);
                return new int[]{reader.getWidth(0), reader.getHeight(0)};
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException ex) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_LOAD_FAILED, "decode",
                    "读取图片尺寸失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * Enforce the decoded pixel budget before any decoding work.
     *
     * @param dimensions stored width and height
     * @throws ImageMaterialException with {@code CONTENT_LIMIT_EXCEEDED} when the budget is exceeded
     */
    private void checkPixelBudget(int[] dimensions) throws ImageMaterialException {
        long pixels = (long) dimensions[0] * dimensions[1];
        if (pixels > config.maxDecodedPixels()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_LIMIT_EXCEEDED, "precheck",
                    "解码像素数超过上限 " + config.maxDecodedPixels() + ", 实际 " + pixels);
        }
    }

    /**
     * Decode the image bytes fully.
     *
     * @param raw raw image bytes
     * @return decoded image
     * @throws ImageMaterialException with {@code IMAGE_LOAD_FAILED} when decoding fails
     */
    private BufferedImage decodeOrThrow(byte[] raw) throws ImageMaterialException {
        try {
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(raw));
            if (decoded == null) {
                throw new ImageMaterialException(MaterialReasons.IMAGE_LOAD_FAILED, "decode", "图片解码失败");
            }
            return decoded;
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_LOAD_FAILED, "decode", "图片解码失败: " + ex.getMessage(),
                    ex);
        }
    }

    /**
     * Compute the SHA-256 hex digest of the given bytes.
     *
     * @param raw input bytes
     * @return lower case hex digest
     */
    public static String sha256Hex(byte[] raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(raw);
            StringBuilder builder = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                builder.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    /**
     * Return the shared asset store.
     *
     * @return the store used by this service
     */
    public ImageAssetStore store() {
        return store;
    }

    /**
     * Return the configured limits.
     *
     * @return active configuration
     */
    public ObservationToolConfig config() {
        return config;
    }
}
