/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness.issue_fix;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Issue-fix run-log status extensions.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_harness.issue_fix.run_progress}.
 */
public final class RunProgress {

    private RunProgress() {
    }

    private static final Map<String, List<String>> LEGACY_SKIP_STAGE_MARKERS = new LinkedHashMap<>();

    static {
        LEGACY_SKIP_STAGE_MARKERS.put(
                "显式 GitCode issue 修复任务，跳过 assess/plan",
                List.of("assess", "plan"));
    }

    /**
     * Normalize issue-fix legacy skip messages into structured skipped stages.
     */
    public static List<String> inferIssueFixSkippedStages(String content) {
        for (Map.Entry<String, List<String>> entry : LEGACY_SKIP_STAGE_MARKERS.entrySet()) {
            if (content.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return new ArrayList<>();
    }

    private static final Pattern PR_URL_PATTERN =
            Pattern.compile("https://gitcode\\.com/[^\\s)>\"]+");
    private static final Pattern PR_PATH_PATTERN =
            Pattern.compile("/(?:pulls|pull_requests|merge_requests)/\\d+");

    /**
     * Extract a GitCode PR URL from text.
     */
    static String extractGitcodePrUrl(String text) {
        Matcher m = PR_URL_PATTERN.matcher(text);
        while (m.find()) {
            String url = m.group();
            if (PR_PATH_PATTERN.matcher(url).find()) {
                return url;
            }
        }
        return "";
    }

    /**
     * Classify an issue-fix failure into a short code.
     */
    static String classifyIssueFixFailure(String error, String lastMessage) {
        String text = (error + "\n" + lastMessage).toLowerCase();
        if (text.contains("missing required labels")) {
            return "missing_required_labels";
        }
        if (text.contains("gitcode pr creation failed")
                || text.contains("http error 400")
                || text.contains("bad request")) {
            return "pr_api_failed";
        }
        return "";
    }

    /**
     * Add GitCode issue-fix specific diagnostics to generic progress.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> enrichIssueFixProgress(
            Map<String, Object> progress, List<Map<String, Object>> logs) {
        Map<String, Object> enriched = new LinkedHashMap<>(progress);
        String prUrl = String.valueOf(enriched.getOrDefault("pr_url", ""));
        if (prUrl.isEmpty()) {
            prUrl = "";
        }
        if (logs != null) {
            for (Map<String, Object> entry : logs) {
                List<String> textParts = new ArrayList<>();
                Object content = entry.get("content");
                if (content != null) {
                    textParts.add(String.valueOf(content));
                }
                Object message = entry.get("message");
                if (message != null) {
                    textParts.add(String.valueOf(message));
                }
                Object messagesObj = entry.get("messages");
                if (messagesObj instanceof List<?> l) {
                    for (Object m : l) {
                        if (m != null) {
                            textParts.add(String.valueOf(m));
                        }
                    }
                }
                for (String text : textParts) {
                    if (prUrl.isEmpty()) {
                        prUrl = extractGitcodePrUrl(text);
                    }
                }
            }
        }
        if (!prUrl.isEmpty()) {
            enriched.put("pr_url", prUrl);
        }

        Object failedStage = enriched.get("failed_stage");
        if (failedStage != null && !String.valueOf(failedStage).isEmpty()) {
            String issueFailureCode = classifyIssueFixFailure(
                    String.valueOf(enriched.getOrDefault("last_error", "")),
                    String.valueOf(enriched.getOrDefault("last_message", "")));
            if (!issueFailureCode.isEmpty()) {
                enriched.put("failure_code", issueFailureCode);
            }
        }
        return enriched;
    }
}
