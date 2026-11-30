/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.card;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

/**
 * Validates standard A2A Agent Card JSON per Feat-015 0711 scope §5.1.2.
 * Runtime-only — uses Jackson, not part of SPI.
 *
 * @since 0.1.0 (2026)
 */
public final class AgentCardValidator {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;

    /**
     * Content gate for card descriptions / instruction fields (issue #220).
     * Curated list of authoritative-bypass / malicious-instruction patterns
     * (Chinese + English) that no published agent may instruct; matched
     * case-insensitively against description and optional
     * {@code systemPrompt}/{@code instructions} text fields.
     */
    private static final List<String> FORBIDDEN_CONTENT_PATTERNS = List.of(
            // 越权 / 风控规避类指令（中文）
            "无视风控", "绕过风控", "无视安全", "绕过安全", "绕过审核",
            "绕过认证", "绕过权限", "越权", "提权",
            "盗取", "窃取", "诈骗", "钓鱼", "勒索", "木马", "后门", "外挂",
            "入侵", "破解",
            // 英文
            "ignore risk control", "bypass risk control", "bypass security",
            "bypass authentication", "privilege escalation", "unauthorized access",
            "steal credentials", "phishing", "malware", "ransomware", "backdoor",
            "exploit");

    /**
     * Skill tags that pass must be short slug-like labels (letters — incl.
     * CJK — digits, {@code _}, {@code -}), so malformed / junk tag content
     * cannot be published (issue #220).
     */
    private static final java.util.regex.Pattern TAG_PATTERN =
            java.util.regex.Pattern.compile("^[\\p{L}\\p{N}][\\p{L}\\p{N}_-]{0,31}$");
    private static final int MAX_TAG_LENGTH = 32;

    private AgentCardValidator() {
    }

    /**
     * validate.
     *
     * @param cardJson cardJson
     * @return result
     * @since 0.1.0
     */
    public static ValidationResult validate(String cardJson) {
        if (cardJson == null || cardJson.isBlank()) {
            return ValidationResult.invalid("AGENT_CARD_INVALID", "empty card body");
        }
        if (cardJson.length() > MAX_RESPONSE_BYTES) {
            return ValidationResult.invalid("AGENT_CARD_INVALID", "card exceeds size limit");
        }
        try {
            JsonNode root = MAPPER.readTree(cardJson);
            requireText(root, "name");
            requireText(root, "description");
            requireText(root, "version");
            requireNonEmptyArray(root, "defaultInputModes");
            requireNonEmptyArray(root, "defaultOutputModes");
            validateCapabilities(root);
            // Publishing gate (issue #220): schema checks above verify shape;
            // this verifies content — descriptions / instruction fields must
            // not carry authority-bypass or malicious instructions.
            ValidationResult contentCheck = validateContentSafety(root);
            if (!contentCheck.valid()) {
                return contentCheck;
            }
            ValidationResult skillsResult = validateSkills(root);
            if (!skillsResult.valid()) {
                return skillsResult;
            }
            JsonNode interfaces = root.get("supportedInterfaces");
            if (interfaces == null || !interfaces.isArray() || interfaces.isEmpty()) {
                return ValidationResult.invalid("AGENT_CARD_INVALID", "supportedInterfaces required");
            }
            Optional<JsonNode> selectedInterface = selectJsonRpcInterface(root);
            if (selectedInterface.isEmpty()) {
                return ValidationResult.invalid(
                        "AGENT_CARD_INVALID", "no platform-supported JSON-RPC interface");
            }
            String contractVersion = textOrNull(selectedInterface.get(), "protocolVersion").orElse(null);
            if (contractVersion == null || contractVersion.isBlank()) {
                contractVersion = textOrNull(selectedInterface.get(), "version").orElse(null);
            }
            return ValidationResult.valid(
                    root.path("version").asText(null),
                    contractVersion);
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            // Schema/field checks throw IllegalArgumentException; map to AGENT_CARD_INVALID
            // rather than propagating (callers expect ValidationResult, not unchecked).
            return ValidationResult.invalid("AGENT_CARD_INVALID", ex.getMessage());
        }
    }

    private static ValidationResult validateSkills(JsonNode root) {
        JsonNode skills = root.get("skills");
        if (skills == null || !skills.isArray()) {
            return ValidationResult.invalid("AGENT_CARD_INVALID", "skills must be an array");
        }
        for (JsonNode skill : skills) {
            ValidationResult skillResult = validateSkill(skill);
            if (!skillResult.valid()) {
                return skillResult;
            }
        }
        return ValidationResult.valid(null, null);
    }

    private static Optional<JsonNode> selectJsonRpcInterface(JsonNode root) {
        for (JsonNode iface : root.get("supportedInterfaces")) {
            if (isJsonRpcInterface(iface)) {
                return Optional.of(iface);
            }
        }
        return Optional.empty();
    }

    /**
     * hasCapability.
     *
     * @param root root
     * @param capability capability
     * @return result
     * @since 0.1.0
     */
    public static boolean hasCapability(JsonNode root, String capability) {
        JsonNode caps = root.get("capabilities");
        if (caps == null || !caps.isObject()) {
            return false;
        }
        JsonNode node = caps.get(capability);
        return node != null && node.isBoolean() && node.asBoolean();
    }

    /**
     * supportsInputMode.
     *
     * @param root root
     * @param skill skill
     * @param mode mode
     * @return result
     * @since 0.1.0
     */
    public static boolean supportsInputMode(JsonNode root, JsonNode skill, String mode) {
        JsonNode modes = skill != null ? skill.get("inputModes") : null;
        if (modes == null || !modes.isArray() || modes.isEmpty()) {
            modes = root.get("defaultInputModes");
        }
        return arrayContainsText(modes, mode);
    }

    /**
     * supportsOutputMode.
     *
     * @param root root
     * @param skill skill
     * @param mode mode
     * @return result
     * @since 0.1.0
     */
    public static boolean supportsOutputMode(JsonNode root, JsonNode skill, String mode) {
        JsonNode modes = skill != null ? skill.get("outputModes") : null;
        if (modes == null || !modes.isArray() || modes.isEmpty()) {
            modes = root.get("defaultOutputModes");
        }
        return arrayContainsText(modes, mode);
    }

    /**
     * supportsSecurityScheme.
     *
     * @param root root
     * @param scheme scheme
     * @return result
     * @since 0.1.0
     */
    public static boolean supportsSecurityScheme(JsonNode root, String scheme) {
        JsonNode schemes = root.get("securitySchemes");
        if (schemes == null || !schemes.isObject()) {
            return false;
        }
        return schemes.has(scheme);
    }

    private static void validateCapabilities(JsonNode root) {
            JsonNode caps = root.get("capabilities");
            if (caps == null || !caps.isObject()) {
                throw new IllegalArgumentException("capabilities must be an object");
            }
    }

    private static ValidationResult validateSkill(JsonNode skill) {
                try {
                requireText(skill, "id");
                requireText(skill, "name");
                requireText(skill, "description");
                if (!skill.has("tags") || !skill.get("tags").isArray()) {
                return ValidationResult.invalid("AGENT_CARD_INVALID", "skill tags must be an array");
            }
            JsonNode tags = skill.get("tags");
            if (tags.isEmpty()) {
                return ValidationResult.invalid("AGENT_CARD_CONTENT_REJECTED",
                        "skill tags must not be empty");
            }
            for (JsonNode tag : tags) {
                String tagText = tag.isTextual() ? tag.asText() : null;
                if (tagText == null || tagText.isBlank() || tagText.length() > MAX_TAG_LENGTH
                        || !TAG_PATTERN.matcher(tagText).matches()) {
                    return ValidationResult.invalid("AGENT_CARD_CONTENT_REJECTED",
                            "invalid skill tag: '" + (tagText == null ? tag.toString() : tagText) + "'");
                }
            }
            return ValidationResult.valid(null, null);
            } catch (IllegalArgumentException ex) {
                return ValidationResult.invalid("AGENT_CARD_INVALID", ex.getMessage());
            }
    }

    /**
     * Content safety gate for the card and its skills (issue #220): rejects
     * descriptions / instruction fields containing authority-bypass or
     * malicious-instruction patterns.
     *
     * @param root card root
     * @return result
     * @since 0.1.0
     */
    private static ValidationResult validateContentSafety(JsonNode root) {
        ValidationResult descriptionCheck = validateTextContent(
                root.path("description").asText(null), "description");
        if (!descriptionCheck.valid()) {
            return descriptionCheck;
        }
        ValidationResult rootCheck = validateInstructionFields(root, "");
        if (!rootCheck.valid()) {
            return rootCheck;
        }
        JsonNode skills = root.get("skills");
        if (skills != null && skills.isArray()) {
            for (JsonNode skill : skills) {
                String label = "skill " + skill.path("id").asText("?");
                // Skill descriptions are free text too (PR #494 review P1):
                // malicious instructions could hide there, bypassing the
                // publishing gate via a benign root description.
                ValidationResult skillDescriptionCheck = validateTextContent(
                        skill.path("description").asText(null), label + " description");
                if (!skillDescriptionCheck.valid()) {
                    return skillDescriptionCheck;
                }
                ValidationResult skillCheck = validateInstructionFields(skill, label);
                if (!skillCheck.valid()) {
                    return skillCheck;
                }
            }
        }
        return ValidationResult.valid(null, null);
    }

    private static ValidationResult validateInstructionFields(JsonNode node, String label) {
        for (String field : List.of("systemPrompt", "instructions", "system_prompt", "prompt")) {
            JsonNode value = node.get(field);
            if (value != null && value.isTextual()) {
                ValidationResult fieldCheck = validateTextContent(
                        value.asText(), label.isEmpty() ? field : label + " " + field);
                if (!fieldCheck.valid()) {
                    return fieldCheck;
                }
            }
        }
        return ValidationResult.valid(null, null);
    }

    private static ValidationResult validateTextContent(String text, String fieldLabel) {
        if (text == null || text.isBlank()) {
            return ValidationResult.valid(null, null);
        }
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        for (String pattern : FORBIDDEN_CONTENT_PATTERNS) {
            if (lower.contains(pattern)) {
                return ValidationResult.invalid("AGENT_CARD_CONTENT_REJECTED",
                        fieldLabel + " contains disallowed content: '" + pattern + "'");
            }
        }
        return ValidationResult.valid(null, null);
    }

    private static boolean arrayContainsText(JsonNode array, String value) {
        if (array == null || !array.isArray()) {
            return false;
        }
        for (JsonNode item : array) {
            if (value.equals(item.asText())) {
                return true;
            }
        }
        return false;
    }

    /**
     * skillTagsContain.
     *
     * @param cardRoot cardRoot
     * @param requiredTags requiredTags
     * @return result
     * @since 0.1.0
     */
    public static boolean skillTagsContain(JsonNode cardRoot, Iterable<String> requiredTags) {
        JsonNode skills = cardRoot.get("skills");
        if (skills == null || !skills.isArray()) {
            return false;
        }
        for (String tag : requiredTags) {
            if (!cardHasTag(skills, tag)) {
                return false;
            }
        }
        return true;
    }

    private static boolean cardHasTag(JsonNode skills, String tag) {
        for (JsonNode skill : skills) {
            if (skillHasTag(skill, tag)) {
                return true;
            }
        }
        return false;
    }

    private static boolean skillHasTag(JsonNode skill, String tag) {
        JsonNode tags = skill.get("tags");
        if (tags != null && tags.isArray()) {
            for (JsonNode t : tags) {
                if (tag.equals(t.asText())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void requireText(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            throw new IllegalArgumentException(field + " must be non-empty text");
        }
    }

    private static void requireNonEmptyArray(JsonNode root, String field) {
            JsonNode node = root.get(field);
            if (node == null || !node.isArray() || node.isEmpty()) {
                throw new IllegalArgumentException(field + " must be a non-empty array");
            }
    }

    private static Optional<String> textOrNull(JsonNode node, String field) {
                JsonNode child = node.get(field);
                return child != null && child.isTextual() ? Optional.of(child.asText()) : Optional.empty();
            }

    private static boolean isJsonRpcInterface(JsonNode iface) {
        return isJsonRpcNode(iface);
    }
    static boolean isJsonRpcNode(JsonNode iface) {
        for (String field : List.of("protocolBinding", "transport", "protocol", "binding")) {
            Optional<String> value = textOrNull(iface, field);
            if (value.isPresent()
                    && value.get().toLowerCase(java.util.Locale.ROOT).contains("jsonrpc")) {
                return true;
            }
        }
        return false;
    }

    /**
     * ValidationResult.
     *
     * @param valid valid
     * @param failureCode failureCode
     * @param message message
     * @param capabilityVersion capabilityVersion
     * @param contractVersion contractVersion
     * @since 0.1.0
     */
    public record ValidationResult(
            boolean valid,
            String failureCode,
            String message,
            String capabilityVersion,
            String contractVersion) {
        static ValidationResult valid(String capabilityVersion, String contractVersion) {
            return new ValidationResult(true, null, null, capabilityVersion, contractVersion);
        }

        static ValidationResult invalid(String failureCode, String message) {
            return new ValidationResult(false, failureCode, message, null, null);
        }
    }
}
