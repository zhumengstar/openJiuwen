/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team;

import com.openjiuwen.agentteams.monitor.MonitorEventType;

import java.util.Map;
import java.util.Set;

/**
 * Team event type resolution.
 *
 * <p>Resolves the SDK's {@link MonitorEventType} into the frontend-consumed
 * {@code team.<category>.<action>} event-type string and its category. The
 * event-type string itself encodes the category and action, so no separate
 * enum/mapping table is needed — except for the {@code message}/{@code broadcast}
 * special cases. Adding new SDK events requires no change to this file.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/event_types.py}.
 */
public final class TeamEventTypes {

    private TeamEventTypes() {
    }

    /**
     * Team event category enum.
     *
     * <p>The frontend displays events in different areas based on the category:
     * <ul>
     *   <li>{@code team.member} — member event area</li>
     *   <li>{@code team.task} — task event area</li>
     *   <li>{@code team.message} — message event area (recorded in history)</li>
     * </ul>
     */
    public enum TeamEventCategory {
        MEMBER("team.member"),
        TASK("team.task"),
        MESSAGE("team.message");

        private final String value;

        TeamEventCategory(String value) {
            this.value = value;
        }

        public String getValue() {
            return value;
        }

        /**
         * Look up a category by its value string.
         */
        public static TeamEventCategory fromValue(String value) {
            for (TeamEventCategory category : values()) {
                if (category.value.equals(value)) {
                    return category;
                }
            }
            throw new IllegalArgumentException("Unknown team event category: " + value);
        }
    }

    /**
     * Result of resolving a team event: the event-type string and its category.
     */
    public record ResolvedEvent(String eventType, TeamEventCategory category) {
    }

    /** Special-case overrides for events that don't fit the {@code <category>_<action>} structure. */
    private static final Map<MonitorEventType, String> TYPE_OVERRIDES = Map.of(
            MonitorEventType.MESSAGE, "team.message.p2p",
            MonitorEventType.BROADCAST, "team.message.broadcast");

    /** SDK events not forwarded to the frontend. */
    private static final Set<MonitorEventType> NOT_FORWARDED = Set.of(
            MonitorEventType.TEAM_CREATED,
            MonitorEventType.TEAM_CLEANED,
            MonitorEventType.TEAM_STANDBY,
            MonitorEventType.MEMBER_CANCELED);

    /**
     * Resolve an SDK event type into a frontend event-type string and category.
     *
     * <p>The event-type string is of the form {@code team.<category>.<action>}:
     * the first segment of the SDK event name (in snake_case) becomes the
     * category, and the remainder becomes the action. For example,
     * {@code MEMBER_STATUS_CHANGED} → {@code team.member.status_changed}.
     * Message/broadcast go through {@link #TYPE_OVERRIDES}.
     *
     * @param sdkEventType the SDK's MonitorEventType
     * @return resolved event, or {@code null} when the event is not forwarded to the frontend
     */
    public static ResolvedEvent resolveTeamEvent(MonitorEventType sdkEventType) {
        if (NOT_FORWARDED.contains(sdkEventType)) {
            return null;
        }
        String typeStr = TYPE_OVERRIDES.get(sdkEventType);
        if (typeStr == null) {
            // e.g. MEMBER_STATUS_CHANGED -> member_status_changed -> team.member.status_changed
            String snake = snakeCase(sdkEventType);
            typeStr = "team." + snake.replaceFirst("_", "\\.");
        }
        // Extract category: the second segment of "team.<category>.<action>"
        String categoryValue = "team." + typeStr.split("\\.")[1];
        TeamEventCategory category = TeamEventCategory.fromValue(categoryValue);
        return new ResolvedEvent(typeStr, category);
    }

    /**
     * Convert an enum name like {@code MEMBER_STATUS_CHANGED} to {@code member_status_changed}.
     */
    private static String snakeCase(MonitorEventType eventType) {
        return eventType.name().toLowerCase(java.util.Locale.ROOT);
    }
}
