/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.rails.validators;

import com.openjiuwen.studio.dsl.rails.ActionConfig;
import com.openjiuwen.studio.dsl.rails.ValidateAction;

import java.util.List;

/**
 * number_range_validate.
 *
 * @since 2026-08-25
 */
public final class NumberRangeValidateAction extends ValidateAction {
    /**
     * NumberRangeValidateAction.
     *
     * @param config config
     */
    public NumberRangeValidateAction(ActionConfig config) {
        super(config);
    }

    /**
     * validateField.
     *
     * @param fieldName fieldName
     * @param value value
     * @return result
     * @since 0.1.0
     */
    @Override
    protected ValidationResult validateField(String fieldName, Object value) {
        Object rangeSpec = extraArgs.get(fieldName);
        if (!(rangeSpec instanceof List<?> list) || list.size() != 2) {
            return ValidationResult.ok(value);
        }
        try {
            double min = toDouble(list.get(0));
            double max = toDouble(list.get(1));
            double num = toDouble(value);
            if (num < min || num > max) {
                return ValidationResult.fail();
            }
            // L1#33 / oracle: only when value itself is int-like (incl. bool) AND both ends are
            // int-like, return int; string "30" stays float even if range ends are ints.
            if (isPythonInt(value) && isPythonInt(list.get(0)) && isPythonInt(list.get(1))) {
                return ValidationResult.ok((long) num);
            }
            return ValidationResult.ok(num);
        } catch (NumberFormatException e) {
            return ValidationResult.fail();
        }
    }

    /**
     * Python {@code isinstance(v, int)} — True for int and bool.
     *
     * @param v value
     * @return whether v is Python-int-like
     */
    private static boolean isPythonInt(Object v) {
        return v instanceof Integer
                || v instanceof Long
                || v instanceof Short
                || v instanceof Byte
                || v instanceof Boolean;
    }

    private static double toDouble(Object v) {
        // Python bool is a subclass of int; float(True) == 1.0.
        if (v instanceof Boolean b) {
            return b ? 1.0D : 0.0D;
        }
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        return Double.parseDouble(String.valueOf(v));
    }
}
