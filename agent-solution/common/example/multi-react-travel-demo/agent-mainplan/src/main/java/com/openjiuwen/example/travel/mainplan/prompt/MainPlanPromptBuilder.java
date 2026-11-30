/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.travel.mainplan.prompt;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Loads {@code /prompts/main-plan-agent-system-prompt.md} from the classpath and
 * substitutes the runtime placeholders ({@code {current_datetime}}, {@code {default_city}},
 * {@code {traveler_name}}, {@code {trip_tool_name}}, {@code {hotel_tool_name}}).
 *
 * <p>Tool identifiers match the agentIds in both static and dynamic catalogs.
 *
 * @since 2026-07-09
 */
public final class MainPlanPromptBuilder {
    private static final String PROMPT_RESOURCE_PATH = "/prompts/main-plan-agent-system-prompt.md";

    private static final String VAR_CURRENT_DATETIME = "{current_datetime}";
    private static final String VAR_DEFAULT_CITY = "{default_city}";
    private static final String VAR_TRAVELER_NAME = "{traveler_name}";
    private static final String VAR_TRIP_TOOL_NAME = "{trip_tool_name}";
    private static final String VAR_HOTEL_TOOL_NAME = "{hotel_tool_name}";

    private MainPlanPromptBuilder() {
    }

    /**
     * Load the system prompt template and substitute the runtime variables.
     *
     * @param defaultCity  the default departure city (e.g. "深圳")
     * @param travelerName the traveler name (may be empty)
     * @return the prepared system prompt
     */
    public static String build(String defaultCity, String travelerName) {
        String prompt = loadResource(PROMPT_RESOURCE_PATH);
        String currentDatetime = LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyy年MM月dd日 HH:mm"));
        return prompt
                .replace(VAR_CURRENT_DATETIME, currentDatetime)
                .replace(VAR_DEFAULT_CITY, defaultCity == null ? "" : defaultCity)
                .replace(VAR_TRAVELER_NAME, travelerName == null ? "" : travelerName)
                .replace(VAR_TRIP_TOOL_NAME, "travel-trip")
                .replace(VAR_HOTEL_TOOL_NAME, "travel-hotel");
    }

    private static String loadResource(String path) {
        try (InputStream is = MainPlanPromptBuilder.class.getResourceAsStream(path)) {
            if (is == null) {
                throw new IllegalStateException("Resource not found: " + path);
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load resource: " + path, e);
        }
    }
}
