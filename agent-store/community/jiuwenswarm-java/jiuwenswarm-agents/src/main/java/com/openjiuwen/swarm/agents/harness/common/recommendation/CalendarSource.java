/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.recommendation;

import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Calendar data source for the proactive recommendation engine.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.recommendation.calendar_source}.
 *
 * <p>Pulls upcoming calendar events from a user-configured MCP calendar server
 * (declared under {@code mcp.servers} in config.yaml with a name containing
 * "calendar"). The engine calls {@link #fetchCalendarEvents(int, int)} each
 * tick to enrich the situation report with real schedule context.
 *
 * <p>Pure data source; never raises. Any failure logs at debug and returns
 * an empty list so the tick continues with conversation-only context.
 */
public final class CalendarSource {

    private static final Logger LOG = LoggerFactory.getLogger(CalendarSource.class);

    private CalendarSource() {
    }

    static final String[] EVENT_TOOL_CANDIDATES = {
            "list_events", "get_events", "search_events", "list_calendars",
    };

    static final String[] EVENT_TITLE_KEYS = {"title", "summary", "subject", "name"};
    static final String[] EVENT_START_KEYS = {"start", "start_time", "dtStart", "startTime", "begin"};
    static final String[] EVENT_END_KEYS = {"end", "end_time", "dtEnd", "endTime", "finish"};
    static final String[] EVENT_LOCATION_KEYS = {"location", "place", "where"};

    /**
     * Return the first enabled {@code mcp.servers} entry whose name contains
     * "calendar".
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> findCalendarServerEntry() {
        List<Map<String, Object>> servers;
        try {
            Map<String, Object> cfg = Config.getConfig();
            Object mcpObj = cfg.get("mcp");
            Object serversObj = mcpObj instanceof Map<?, ?> mcp ? mcp.get("servers") : null;
            if (serversObj instanceof List<?> l) {
                servers = (List<Map<String, Object>>) (List<?>) l;
            } else {
                return null;
            }
        } catch (Exception e) {
            LOG.debug("[CalendarSource] get_mcp_servers failed: {}", e.getMessage());
            return null;
        }
        for (Map<String, Object> entry : servers) {
            Object nameObj = entry.get("name");
            String name = nameObj != null ? String.valueOf(nameObj).toLowerCase() : "";
            Object enabledObj = entry.get("enabled");
            boolean enabled = enabledObj == null || Boolean.parseBoolean(String.valueOf(enabledObj));
            if (name.contains("calendar") && enabled) {
                return entry;
            }
        }
        return null;
    }

    /**
     * Fetch upcoming calendar events from the configured MCP calendar server.
     *
     * @param maxEvents       cap on the number of events returned
     * @param lookaheadHours  time window from now into the future to query
     * @return a list of normalized event maps (keys: title, start, end,
     *         location); empty list on any failure — never throws
     */
    public static List<Map<String, Object>> fetchCalendarEvents(
            int maxEvents, int lookaheadHours) {
        try {
            Map<String, Object> entry = findCalendarServerEntry();
            if (entry == null) {
                LOG.debug("[CalendarSource] no enabled calendar MCP server configured");
                return new ArrayList<>();
            }
            Object nameObj = entry.get("name");
            String serverName = nameObj != null ? String.valueOf(nameObj).trim() : "";
            if (serverName.isEmpty()) {
                return new ArrayList<>();
            }

            Object tool = resolveEventTool(serverName);
            if (tool == null) {
                LOG.debug("[CalendarSource] no event-listing tool found on server '{}'" +
                        " (tried {})", serverName, String.join(", ", EVENT_TOOL_CANDIDATES));
                return new ArrayList<>();
            }

            OffsetDateTime now = Instant.now().atOffset(ZoneOffset.UTC);
            String startIso = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            String endIso = now.plusHours(lookaheadHours).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

            Map<String, Object> args = new LinkedHashMap<>();
            args.put("start", startIso);
            args.put("end", endIso);

            Object out = invokeMcpTool(tool, args);
            List<Object> events = extractEvents(out);
            if (events.isEmpty()) {
                LOG.debug("[CalendarSource] server '{}' returned no events for {}..{}",
                        serverName, startIso, endIso);
                return new ArrayList<>();
            }

            List<Map<String, Object>> normalized = new ArrayList<>();
            for (Object ev : events) {
                Map<String, Object> norm = normalizeEvent(ev);
                if (!String.valueOf(norm.get("title")).isEmpty()) {
                    normalized.add(norm);
                }
            }
            if (normalized.size() > maxEvents) {
                normalized = normalized.subList(0, maxEvents);
            }
            return normalized;
        } catch (Exception e) {
            LOG.debug("[CalendarSource] fetch failed (skipping): {}", e.getMessage(), e);
            return new ArrayList<>();
        }
    }

    /** Overload with defaults. */
    public static List<Map<String, Object>> fetchCalendarEvents() {
        return fetchCalendarEvents(10, 24);
    }

    /**
     * Probe candidate tool names on the named MCP server; return the first
     * MCPTool found.
     */
    private static Object resolveEventTool(String serverName) {
        // TODO: Wire Runner.resource_mgr.get_mcp_tool(name, server_name) via SPI.
        // Risk decision 9: agent-core-java MCP tool registry interface not yet
        // confirmed; return null (no calendar integration) until wired.
        LOG.debug("[CalendarSource] resolveEventTool stubbed for server '{}'", serverName);
        return null;
    }

    private static Object invokeMcpTool(Object tool, Map<String, Object> args) {
        // TODO: Wire tool.invoke(args) once MCP tool interface is available.
        return null;
    }

    /**
     * Loosely extract an events list from an MCP tool invoke() result.
     */
    @SuppressWarnings("unchecked")
    static List<Object> extractEvents(Object out) {
        if (out == null) {
            return new ArrayList<>();
        }
        if (!(out instanceof Map<?, ?> outMap)) {
            return new ArrayList<>();
        }
        Object resultObj = outMap.get("result");
        if (resultObj == null) {
            resultObj = out;
        }

        if (resultObj instanceof String s) {
            try {
                resultObj = Json.parseList(s);
            } catch (Exception e1) {
                try {
                    resultObj = Json.parseMap(s);
                } catch (Exception e2) {
                    return new ArrayList<>();
                }
            }
            if (resultObj instanceof String s2) {
                try {
                    resultObj = Json.parseList(s2);
                } catch (Exception e3) {
                    try {
                        resultObj = Json.parseMap(s2);
                    } catch (Exception e4) {
                        return new ArrayList<>();
                    }
                }
            }
        }

        if (resultObj instanceof Map<?, ?> m) {
            for (String key : new String[]{"events", "items", "data", "result"}) {
                Object val = m.get(key);
                if (val instanceof List<?> l) {
                    return (List<Object>) (List<?>) l;
                }
            }
            if (hasAnyKey(m, EVENT_TITLE_KEYS)) {
                return new ArrayList<>(List.of((Map<String, Object>) (Map<?, ?>) m));
            }
            return new ArrayList<>();
        }
        if (resultObj instanceof List<?> l) {
            return (List<Object>) (List<?>) l;
        }
        return new ArrayList<>();
    }

    private static boolean hasAnyKey(Map<?, ?> m, String[] keys) {
        for (String k : keys) {
            if (m.get(k) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pick the first present key from each candidate set into a flat map.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> normalizeEvent(Object ev) {
        Map<String, Object> norm = new LinkedHashMap<>();
        if (!(ev instanceof Map<?, ?> evMap)) {
            return norm;
        }
        Map<String, Object> m = (Map<String, Object>) (Map<?, ?>) evMap;
        norm.put("title", firstPresent(m, EVENT_TITLE_KEYS));
        norm.put("start", firstPresent(m, EVENT_START_KEYS));
        norm.put("end", firstPresent(m, EVENT_END_KEYS));
        norm.put("location", firstPresent(m, EVENT_LOCATION_KEYS));
        return norm;
    }

    private static String firstPresent(Map<String, Object> d, String[] keys) {
        for (String k : keys) {
            Object val = d.get(k);
            if (val == null) {
                continue;
            }
            if (val instanceof Map<?, ?> vm) {
                for (String sub : new String[]{"dateTime", "date", "value"}) {
                    Object subVal = vm.get(sub);
                    if (subVal != null && !String.valueOf(subVal).isEmpty()) {
                        return String.valueOf(subVal);
                    }
                }
            }
            if (val instanceof List<?> l && !l.isEmpty()) {
                return String.valueOf(l.get(0));
            }
            String s = String.valueOf(val);
            if (!s.isEmpty()) {
                return s;
            }
        }
        return "";
    }
}
