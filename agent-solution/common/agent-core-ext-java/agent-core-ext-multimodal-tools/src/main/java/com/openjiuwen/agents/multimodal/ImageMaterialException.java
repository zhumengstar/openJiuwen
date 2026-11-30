/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal;

/**
 * Checked failure carrying a structured reason and the pipeline stage where it occurred.
 *
 * @since 0.1.3
 */
public class ImageMaterialException extends Exception {
    private static final long serialVersionUID = 1L;

    private final String reason;
    private final String stage;

    /**
     * Create an exception with a reason, stage and message.
     *
     * @param reason  structured failure reason from {@link MaterialReasons}
     * @param stage   pipeline stage where the failure occurred
     * @param message human readable message
     */
    public ImageMaterialException(String reason, String stage, String message) {
        super(message);
        this.reason = reason;
        this.stage = stage;
    }

    /**
     * Create an exception with a reason, stage, message and cause.
     *
     * @param reason  structured failure reason from {@link MaterialReasons}
     * @param stage   pipeline stage where the failure occurred
     * @param message human readable message
     * @param cause   underlying cause
     */
    public ImageMaterialException(String reason, String stage, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
        this.stage = stage;
    }

    /**
     * Return the structured failure reason.
     *
     * @return reason constant from {@link MaterialReasons}
     */
    public String getReason() {
        return reason;
    }

    /**
     * Return the pipeline stage where the failure occurred.
     *
     * @return stage name such as {@code load}, {@code decode} or {@code process}
     */
    public String getStage() {
        return stage;
    }
}
