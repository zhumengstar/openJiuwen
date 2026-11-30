/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.asset;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.openjiuwen.da.assembly.DaAssetException;

/**
 * 资产元数据 YAML 解析工具（kebab-case 键名，未知字段容忍）。
 *
 * @since 0.1.1
 */
public final class AssetYaml {
    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(new YAMLFactory())
            .setPropertyNamingStrategy(PropertyNamingStrategies.KEBAB_CASE)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private AssetYaml() {
    }

    /**
     * 解析元数据 YAML 文本。
     *
     * @param <T> 目标类型
     * @param yaml YAML 文本
     * @param type 目标类型
     * @param assetName 资产名（错误描述用）
     * @return 解析结果
     */
    public static <T> T parse(String yaml, Class<T> type, String assetName) {
        try {
            T parsed = YAML_MAPPER.readValue(yaml, type);
            if (parsed == null) {
                throw new DaAssetException("asset metadata empty asset=" + assetName);
            }
            return parsed;
        } catch (JsonProcessingException ex) {
            throw new DaAssetException("asset metadata yaml parse failed asset=" + assetName
                    + " reason=" + ex.getMessage(), ex);
        }
    }
}
