/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.security;

import com.openjiuwen.service.spec.dto.ServeRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 文件输入白名单校验器（Handler 层业务校验，FEAT-036 业务层义务）。
 *
 * <p>DA 有文档上传场景，业务层文件类型白名单校验在宿主 Handler 层实现
 * （Handler 层纵深校验先例：EdpaExtHandler.validateInputSecurity；
 * 文件类型白名单为 DA 新增能力，仓内无既有实现）。
 * 不支持的文件类型抛出等价于 EDP-FILE-003 的业务错误表面（DA-FILE-003），
 * 上层 JSON-RPC 框架映射为 -32602 无效参数错误；协议层校验归 runtime，宿主不重复。</p>
 *
 * @since 0.1.1
 */
public class DaFileWhitelistValidator {
    /**
     * 非白名单文件类型的业务错误码（等价于 EDP-FILE-003 的错误表面）。
     */
    public static final String ERROR_CODE = "DA-FILE-003";

    private static final Logger LOGGER = LoggerFactory.getLogger(DaFileWhitelistValidator.class);
    private static final String FILE_PART_KEY = "file";
    private static final String FILE_NAME_KEY = "name";
    private static final String FLAT_FILE_NAME_KEY = "filename";
    private static final String PARTS_KEY = "parts";
    private static final String KIND_KEY = "kind";

    private final Set<String> whitelist;

    /**
     * 构造校验器。
     *
     * @param whitelist 允许的扩展名列表（不含点，大小写不敏感）；空列表表示不启用校验
     */
    public DaFileWhitelistValidator(List<String> whitelist) {
        this.whitelist = new TreeSet<>();
        for (String extension : whitelist) {
            if (extension != null && !extension.isBlank()) {
                this.whitelist.add(extension.trim().toLowerCase(Locale.ROOT));
            }
        }
    }

    /**
     * 校验请求中的文件 part 类型。
     *
     * @param request 服务请求
     * @throws IllegalArgumentException 文件类型不在白名单时抛出（错误码 DA-FILE-003）
     */
    public void validate(ServeRequest request) {
        if (whitelist.isEmpty() || request == null || request.getMessages() == null) {
            return;
        }
        for (Map<String, Object> message : request.getMessages()) {
            Object partsObj = message.get(PARTS_KEY);
            if (partsObj instanceof List<?> parts) {
                validateParts(parts);
            }
        }
    }

    /**
     * 校验单个文件名扩展名（issue #367：DA 兼容端点 mediaIds 媒体路径等
     * 不经 parts 形状的入站通道复用本口；校验器未启用时为空操作）。
     *
     * @param fileName 文件名
     * @throws IllegalArgumentException 文件类型不在白名单时抛出（错误码 DA-FILE-003）
     */
    public void validateFileName(String fileName) {
        if (whitelist.isEmpty() || fileName == null || fileName.isBlank()) {
            return;
        }
        checkExtension(fileName);
    }

    /**
     * 校验器是否启用（白名单非空）。
     *
     * @return true 表示启用
     */
    public boolean isActive() {
        return !whitelist.isEmpty();
    }

    private void validateParts(List<?> parts) {
        for (Object part : parts) {
            if (part instanceof Map<?, ?> partMap) {
                extractFileName(partMap).ifPresent(this::checkExtension);
            }
        }
    }

    private static Optional<String> extractFileName(Map<?, ?> partMap) {
        Object fileObj = partMap.get(FILE_PART_KEY);
        if (fileObj instanceof Map<?, ?> fileMap && fileMap.get(FILE_NAME_KEY) instanceof String name) {
            return Optional.of(name);
        }
        Object kindObj = partMap.get(KIND_KEY);
        if (FILE_PART_KEY.equals(kindObj) && partMap.get(FILE_NAME_KEY) instanceof String name) {
            return Optional.of(name);
        }
        // issue #367：runtime 适配层归一形状（kind=raw|url|data，文件名平铺小写 filename）
        if (partMap.get(FLAT_FILE_NAME_KEY) instanceof String flatName && !flatName.isBlank()) {
            return Optional.of(flatName);
        }
        return Optional.empty();
    }

    private void checkExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String extension = dot >= 0 ? fileName.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        if (!whitelist.contains(extension)) {
            LOGGER.warn("file type rejected by whitelist fileName={} extension={}", fileName, extension);
            throw new IllegalArgumentException(
                    ERROR_CODE + ": file type '" + extension + "' not allowed, file=" + fileName);
        }
    }
}
