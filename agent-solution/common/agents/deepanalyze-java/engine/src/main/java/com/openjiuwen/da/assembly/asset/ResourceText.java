/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.asset;

import com.openjiuwen.da.assembly.DaAssetException;

import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 资源文本读取工具：按位置（classpath: / file: 等）读取 UTF-8 文本。
 *
 * @since 0.1.1
 */
public final class ResourceText {
    private ResourceText() {
    }

    /**
     * 用默认资源加载器读取文本。
     *
     * @param location 资源位置
     * @return 文本内容
     */
    public static String read(String location) {
        return read(new DefaultResourceLoader(), location);
    }

    /**
     * 读取文本。
     *
     * @param resourceLoader 资源加载器
     * @param location 资源位置
     * @return 文本内容
     */
    public static String read(ResourceLoader resourceLoader, String location) {
        Resource resource = resourceLoader.getResource(location);
        if (!resource.exists()) {
            throw new DaAssetException("resource missing location=" + location);
        }
        try (InputStream input = resource.getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new DaAssetException("resource read failed location=" + location + " reason=" + ex.getMessage(),
                    ex);
        }
    }
}
