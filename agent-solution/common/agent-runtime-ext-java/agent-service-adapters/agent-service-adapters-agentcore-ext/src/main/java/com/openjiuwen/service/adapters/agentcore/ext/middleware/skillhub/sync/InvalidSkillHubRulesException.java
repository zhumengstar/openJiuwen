/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

/**
 * Raised when a visible or version rule source does not match its required schema.
 *
 * <p>The message is deliberately free of rule content: it names only the source and the structural
 * reason, so a misconfigured file can be diagnosed without exposing skill identifiers or paths
 * outside the configured rule source.</p>
 */
final class InvalidSkillHubRulesException extends IllegalArgumentException {
    private final RuleSourceKind ruleSourceKind;
    private final String source;
    private final String detail;
    private final ExternalListFileLoader.Source diagnosticSource;

    /**
     * Creates a typed configuration failure.
     *
     * @param ruleSourceKind configured rule source kind
     * @param input configured rule input carrying its real source marker
     * @param detail structural reason without rule content
     */
    InvalidSkillHubRulesException(RuleSourceKind ruleSourceKind, ExternalListFileLoader.Input input, String detail) {
        super("Invalid SkillHub " + ruleSourceKind.name().toLowerCase() + " rules source="
                + (input.file() ? input.path() : "INLINE") + ": " + detail);
        this.ruleSourceKind = ruleSourceKind;
        this.source = input.file() ? input.path() : "INLINE";
        this.detail = detail;
        this.diagnosticSource = new ExternalListFileLoader.Source(
                input.file() ? "FILE" : "INLINE", input.path(), "", 0);
    }

    /**
     * Returns the configured rule source kind.
     *
     * @return either VISIBLE or VERSION
     */
    RuleSourceKind ruleSourceKind() {
        return ruleSourceKind;
    }

    /**
     * Returns the configured source that failed validation.
     *
     * @return file path, or {@code INLINE} for properties
     */
    String source() {
        return source;
    }

    /**
     * Returns the structural reason without rule content.
     *
     * @return human-readable validation failure
     */
    String detail() {
        return detail;
    }

    /**
     * Returns a report-friendly source marker even when rules could not be parsed.
     *
     * @return source kind and path, with an empty fingerprint and count
     */
    ExternalListFileLoader.Source diagnosticSource() {
        return diagnosticSource;
    }

    /**
     * Configured rule source whose schema failed validation.
     */
    enum RuleSourceKind {
        VISIBLE, VERSION
    }
}
