/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * 控制器 IR 加载器（§7 §4.2）：解析 JSON / Map 为深拷贝只读视图并提取版本；
 * 不做引用解析（归 ControllerIrSource）与 schema 校验（归 ControllerIrSchemaValidator）。
 *
 * @since 0.1.2
 */
public final class ControllerIrLoader {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 加载 IR：Map 走深拷贝，JSON 字符串走解析；两者都不修改入参。
     *
     * @param input IR Map 或 JSON 字符串
     * @param sourcePath 诊断用来源路径
     * @return 只读 IR 视图 + 来源路径 + 顶层 agentVersion（缺省 null）
     * @throws ControllerIrAssembleException 输入非 Map / JSON 字符串、JSON 不可解析或内容为空
     */
    public LoadedControllerIr load(Object input, String sourcePath) {
        Map<String, Object> ir;
        if (input instanceof Map<?, ?> map) {
            ir = deepCopy(map);
        } else if (input instanceof String json) {
            try {
                ir = MAPPER.readValue(json, new TypeReference<>() {
                });
            } catch (JsonProcessingException e) {
                throw ControllerIrAssembleException.of(
                        ControllerIrAssembleException.CONTROLLER_IR_INVALID,
                        "IR JSON 不可解析: " + sourcePath, e);
            }
        } else {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_INVALID,
                    "IR 输入必须是 Map 或 JSON 字符串: " + sourcePath);
        }
        if (ir == null) {
            throw ControllerIrAssembleException.of(
                    ControllerIrAssembleException.CONTROLLER_IR_INVALID,
                    "IR 内容为空: " + sourcePath);
        }
        Object agentVersion = ir.get("agentVersion");
        return new LoadedControllerIr(ir, sourcePath, agentVersion instanceof String s ? s : null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopy(Map<?, ?> map) {
        return MAPPER.convertValue(map, new TypeReference<Map<String, Object>>() {
        });
    }
}
