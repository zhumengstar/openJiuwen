/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.exceptionrecovery;

import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.flowexception.WorkflowAbortException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 1:1 of Python {@code exception_handler} recovery helpers.
 *
 * @since 2026-09-03
 */
public final class ExceptionRecovery {
    /** Python {@code EXCEPTION_OUTPUT_RESULT}. */
    public static final String RESULT_KEY = "result";

    /** Python {@code EXCEPTION_OUTPUT_RESULT_FAILED}. */
    public static final String RESULT_FAILED = "1";

    /** Python {@code CLASSIFICATION_ID} / {@code INVALID_CLASSIFICATION_ID}. */
    public static final String CLASSIFICATION_ID_KEY = "classificationId";

    /** Python invalid classification id on error branch. */
    public static final int INVALID_CLASSIFICATION_ID = -1;

    /**
     * Utility class — not instantiable.
     */
    private ExceptionRecovery() {
        throw new AssertionError("utility class");
    }

    /**
     * Try defaultOutputs then errorBranch; empty means rethrow.
     *
     * @param error failure from node invoke
     * @param config parsed exceptionProcess
     * @return recovered flat fields, or empty
     */
    public static Optional<Map<String, Object>> tryRecover(Throwable error, ExceptionProcessConfig config) {
        if (error instanceof WorkflowAbortException) {
            return Optional.empty();
        }
        Optional<Map<String, Object>> viaDefaults = tryDefaultOutputs(error, config);
        if (viaDefaults.isPresent()) {
            return viaDefaults;
        }
        return tryErrorBranch(error, config);
    }

    /**
     * Recover via defaultOutputs when applicable.
     *
     * @param error failure from node invoke
     * @param config parsed exceptionProcess
     * @return recovered flat fields (incl. isSuccess/errorBody), or empty to rethrow
     */
    public static Optional<Map<String, Object>> tryDefaultOutputs(
            Throwable error, ExceptionProcessConfig config) {
        if (config == null || !config.isDefaultOutputs()) {
            return Optional.empty();
        }
        if (error instanceof WorkflowAbortException) {
            return Optional.empty();
        }
        return Optional.of(handleDefaultOutputs(error, config));
    }

    /**
     * Recover via errorBranch when applicable.
     *
     * @param error failure from node invoke
     * @param config parsed exceptionProcess
     * @return recovered flat fields, or empty to rethrow
     */
    public static Optional<Map<String, Object>> tryErrorBranch(
            Throwable error, ExceptionProcessConfig config) {
        if (config == null || !config.isErrorBranch()) {
            return Optional.empty();
        }
        if (error instanceof WorkflowAbortException) {
            return Optional.empty();
        }
        return Optional.of(handleErrorBranch(error));
    }

    /**
     * Python {@code _handle_default_outputs}.
     *
     * @param error error
     * @param config config
     * @return merged recovery map
     */
    public static Map<String, Object> handleDefaultOutputs(Throwable error, ExceptionProcessConfig config) {
        Map<String, Object> base = deepCopyMap(config.outputsSchema());
        Map<String, Object> merged = mergeDicts(base, config.defaultOutputs());
        merged.putAll(formatInnerException(error));
        return merged;
    }

    /**
     * Python {@code _handle_error_branch}.
     *
     * @param error error
     * @return error-branch recovery map
     */
    public static Map<String, Object> handleErrorBranch(Throwable error) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(RESULT_KEY, RESULT_FAILED);
        out.put(CLASSIFICATION_ID_KEY, INVALID_CLASSIFICATION_ID);
        out.putAll(formatInnerException(error));
        return out;
    }

    /**
     * Python {@code _format_inner_exception}.
     *
     * <p>Business failures ({@link NodeExecutionException}) transmit their real Python error code;
     * anything else falls back to {@code -1} exactly like Python does for non
     * {@code JiuWenBaseException} throwables.
     *
     * @param error error
     * @return isSuccess + errorBody
     */
    public static Map<String, Object> formatInnerException(Throwable error) {
        String message;
        int errorCode = NodeExecutionException.NO_ERROR_CODE;
        if (error instanceof NodeExecutionException ne) {
            message = ne.getMessage() == null ? ne.causeCode().name() : ne.getMessage();
            errorCode = ne.errorCode();
        } else if (error != null) {
            String detail = error.getMessage();
            String name = error.getClass().getSimpleName();
            message = detail == null || detail.isEmpty() ? name : name + ": " + detail;
        } else {
            message = "unknown";
        }
        Map<String, Object> errorBody = new LinkedHashMap<>();
        errorBody.put("errorMessage", message);
        errorBody.put("errorCode", errorCode);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("isSuccess", Boolean.FALSE);
        out.put("errorBody", errorBody);
        return out;
    }

    /**
     * Deep-merge defaultOutputs onto an origin map (Python {@code _merge_dicts}).
     *
     * @param origin base map
     * @param defaults overrides
     * @return merged map
     */
    static Map<String, Object> mergeDicts(Map<String, Object> origin, Map<String, Object> defaults) {
        Map<String, Object> result = new LinkedHashMap<>(origin == null ? Map.of() : origin);
        if (defaults == null) {
            return result;
        }
        for (Map.Entry<String, Object> e : defaults.entrySet()) {
            String key = e.getKey();
            Object defVal = e.getValue();
            if (result.containsKey(key)
                    && result.get(key) instanceof Map<?, ?> originChild
                    && defVal instanceof Map<?, ?> defChild) {
                Map<String, Object> o = new LinkedHashMap<>();
                originChild.forEach((k, v) -> o.put(String.valueOf(k), v));
                Map<String, Object> d = new LinkedHashMap<>();
                defChild.forEach((k, v) -> d.put(String.valueOf(k), v));
                result.put(key, mergeDicts(o, d));
            } else {
                result.put(key, defVal);
            }
        }
        return result;
    }

    /**
     * Shallow-recursive copy of a string-keyed map.
     *
     * @param src source
     * @return mutable copy
     */
    private static Map<String, Object> deepCopyMap(Map<String, Object> src) {
        if (src == null || src.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : src.entrySet()) {
            Object v = e.getValue();
            if (v instanceof Map<?, ?> m) {
                Map<String, Object> nested = new LinkedHashMap<>();
                m.forEach((k, val) -> nested.put(String.valueOf(k), val));
                copy.put(e.getKey(), deepCopyMap(nested));
            } else {
                copy.put(e.getKey(), v);
            }
        }
        return copy;
    }
}
