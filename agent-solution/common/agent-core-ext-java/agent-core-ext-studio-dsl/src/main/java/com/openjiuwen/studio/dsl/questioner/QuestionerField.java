/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.questioner;

import java.util.Map;

/**
 * Questioner field definition.
 *
 * @since 2026-08-25
 */
public final class QuestionerField {
    private final String fieldName;
    private final String description;
    private final String type;
    private final String cnFieldName;
    private final boolean required;
    private final Object defaultValue;
    private final boolean reflection;

    /**
     * QuestionerField.
     *
     * @param fieldName fieldName
     * @param description description
     * @param type type
     * @param cnFieldName cnFieldName
     * @param required required
     * @param defaultValue defaultValue
     * @param reflection reflection
     */
    public QuestionerField(
            String fieldName,
            String description,
            String type,
            String cnFieldName,
            boolean required,
            Object defaultValue,
            boolean reflection) {
        this.fieldName = fieldName;
        this.description = description == null ? "" : description;
        this.type = type == null || type.isBlank() ? "string" : type;
        this.cnFieldName = cnFieldName == null || cnFieldName.isBlank() ? fieldName : cnFieldName;
        this.required = required;
        this.defaultValue = defaultValue;
        this.reflection = reflection;
    }

    /**
     * fromMap.
     *
     * @param m m
     * @return result
     */
    public static QuestionerField fromMap(Map<String, Object> m) {
        // Studio IR 写蛇形键（QuestionerNodeAdapter），运行时两种都认（ir_converter._build_questioner_fields）。
        String name = first(m, "fieldName", "field_name", "id", "name");
        String desc = first(m, "description", "desc");
        String type = first(m, "type");
        if (type.isBlank()) {
            type = "string";
        }
        String cn = first(m, "cnFieldName", "cn_field_name");
        boolean required = bool(m.get("required"));
        Object def = m.get("defaultValue");
        if (def == null) {
            def = m.get("default_value");
        }
        boolean reflection = bool(m.get("reflection"));
        return new QuestionerField(name, desc, type, cn, required, def, reflection);
    }

    private static String first(Map<String, Object> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v != null && !String.valueOf(v).isBlank()) {
                return String.valueOf(v);
            }
        }
        return "";
    }

    private static boolean bool(Object o) {
        return o instanceof Boolean b && b;
    }

    /**
     * fieldName.
     *
     * @return fieldName
     */
    public String fieldName() {
        return fieldName;
    }

    /**
     * description.
     *
     * @return description
     */
    public String description() {
        return description;
    }

    /**
     * type.
     *
     * @return type
     */
    public String type() {
        return type;
    }

    /**
     * cnFieldName.
     *
     * @return cnFieldName
     */
    public String cnFieldName() {
        return cnFieldName;
    }

    /**
     * required.
     *
     * @return required
     */
    public boolean required() {
        return required;
    }

    /**
     * defaultValue.
     *
     * @return defaultValue
     */
    public Object defaultValue() {
        return defaultValue;
    }

    /**
     * reflection.
     *
     * @return reflection
     */
    public boolean reflection() {
        return reflection;
    }
}
