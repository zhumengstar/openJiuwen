/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness.issue_fix;

import com.openjiuwen.swarm.agents.harness.common.auto_harness.Capabilities;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Issue-fix facade that keeps GitCode issue handling out of core service.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_harness.issue_fix.service}.
 *
 * <p>Coordinates GitCode issue ingestion as an auto-harness capability.
 */
public final class IssueFixService implements Capabilities.AutoHarnessCapability {

    private static final Logger LOG = LoggerFactory.getLogger(IssueFixService.class);

    private static final Set<String> RUNNING_STATUSES = new HashSet<>(Arrays.asList(
            "running", "task_created", "queued", "pending"));
    private static final String META_EVOLVE_PIPELINE = "meta_evolve";

    private final Object taskStore;
    private final IssueStateStore issueStateStore;
    private final IssueMatrixStore issueMatrixStore;
    private final Object harnessService;
    private final Supplier<Object> baseConfigGetter;
    private final String defaultRepoUrl;

    public IssueFixService(Object taskStore, IssueStateStore issueStateStore,
                           IssueMatrixStore issueMatrixStore, Object harnessService,
                           Supplier<Object> baseConfigGetter, String defaultRepoUrl) {
        this.taskStore = taskStore;
        this.issueStateStore = issueStateStore;
        this.issueMatrixStore = issueMatrixStore;
        this.harnessService = harnessService;
        this.baseConfigGetter = baseConfigGetter;
        this.defaultRepoUrl = defaultRepoUrl;
    }

    @Override
    public Map<String, Object> handle(String action, Map<String, Object> params, Object model) {
        if ("process_once".equals(action) || "watch_once".equals(action)) {
            return processGitcodeIssuesOnce(params, model);
        }
        if ("state_list".equals(action) || "list_states".equals(action)) {
            return listGitcodeIssueStates();
        }
        if ("delete".equals(action)) {
            return deleteIssueStates(params);
        }
        if ("matrix".equals(action)) {
            return refreshIssueMatrix(params);
        }
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("error", "未知 issue-fix 操作: " + action);
        return err;
    }

    // ── Repo / token resolution ──────────────────────────────────

    static String[] parseRepoIdentifier(String repo) {
        String raw = repo != null ? repo.strip() : "";
        if (raw.isEmpty()) {
            return new String[]{"", ""};
        }
        String cleaned = raw;
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.endsWith(".git")) {
            cleaned = cleaned.substring(0, cleaned.length() - 4);
        }
        String[] parts = cleaned.split("/");
        List<String> nonEmpty = new ArrayList<>();
        for (String p : parts) {
            if (!p.isEmpty()) {
                nonEmpty.add(p);
            }
        }
        if (nonEmpty.size() >= 2) {
            return new String[]{nonEmpty.get(nonEmpty.size() - 2), nonEmpty.get(nonEmpty.size() - 1)};
        }
        return new String[]{"", ""};
    }

    @SuppressWarnings("unchecked")
    private String[] resolveTargetRepo(Map<String, Object> params) {
        String owner = String.valueOf(params.getOrDefault("owner", "")).strip();
        String repo = String.valueOf(params.getOrDefault("repo_name", "")).strip();
        if (!owner.isEmpty() && !repo.isEmpty()) {
            return new String[]{owner, repo};
        }
        String repoParam = String.valueOf(params.getOrDefault("repo", "")).strip();
        if (!repoParam.isEmpty()) {
            String[] parsed = parseRepoIdentifier(repoParam);
            if (!parsed[0].isEmpty() && !parsed[1].isEmpty()) {
                return parsed;
            }
        }
        Object baseConfig = baseConfigGetter.get();
        String repoUrl = defaultRepoUrl;
        if (baseConfig != null) {
            try {
                Object ru = baseConfig.getClass().getMethod("getRepoUrl").invoke(baseConfig);
                if (ru != null && !String.valueOf(ru).isEmpty()) {
                    repoUrl = String.valueOf(ru);
                }
            } catch (Exception ignored) {
                // fallthrough
            }
        }
        return parseRepoIdentifier(repoUrl);
    }

    private String resolveAccessToken(Map<String, Object> params) {
        String token = String.valueOf(params.getOrDefault("access_token", "")).strip();
        if (!token.isEmpty()) {
            return token;
        }
        String envToken = System.getenv("GITCODE_ACCESS_TOKEN");
        if (envToken != null && !envToken.isBlank()) {
            return envToken.strip();
        }
        Object baseConfig = baseConfigGetter.get();
        if (baseConfig != null) {
            try {
                Object t = baseConfig.getClass().getMethod("resolveGitcodeToken").invoke(baseConfig);
                if (t != null) {
                    return String.valueOf(t).strip();
                }
            } catch (Exception ignored) {
                // fallthrough
            }
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private static List<String> parseStringTuple(Object value, List<String> def) {
        if (value == null) {
            return def;
        }
        if (value instanceof String s) {
            List<String> result = new ArrayList<>();
            for (String part : s.split(",")) {
                String p = part.strip();
                if (!p.isEmpty()) {
                    result.add(p);
                }
            }
            return result;
        }
        if (value instanceof List<?> l) {
            List<String> result = new ArrayList<>();
            for (Object part : l) {
                String p = String.valueOf(part).strip();
                if (!p.isEmpty()) {
                    result.add(p);
                }
            }
            return result;
        }
        return def;
    }

    private static List<Integer> parseIssueNumbers(Object value) {
        if (value == null) {
            return new ArrayList<>();
        }
        List<Object> rawParts;
        if (value instanceof String s) {
            rawParts = new ArrayList<>();
            for (String part : s.replace("，", ",").split(",")) {
                rawParts.add(part.strip());
            }
        } else if (value instanceof Number n) {
            rawParts = new ArrayList<>(List.of(n));
        } else if (value instanceof List<?> l) {
            rawParts = new ArrayList<>(l);
        } else {
            return new ArrayList<>();
        }

        List<Integer> numbers = new ArrayList<>();
        for (Object part : rawParts) {
            try {
                int number = part instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(part));
                if (number > 0 && !numbers.contains(number)) {
                    numbers.add(number);
                }
            } catch (NumberFormatException e) {
                // skip
            }
        }
        return numbers;
    }

    // ── Actions ────────────────────────────────────────────────

    public Map<String, Object> processGitcodeIssuesOnce(Map<String, Object> params, Object model) {
        String token = resolveAccessToken(params);
        if (token.isEmpty()) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "缺少 GitCode Access Token，请配置 gitcode.access_token 或 GITCODE_ACCESS_TOKEN");
            return err;
        }

        String[] ownerRepo = resolveTargetRepo(params);
        String owner = ownerRepo[0];
        String repo = ownerRepo[1];
        if (owner.isEmpty() || repo.isEmpty()) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "无法解析 GitCode 仓库，请传入 repo=openJiuwen/jiuwenswarm");
            return err;
        }

        int maxIssues = toInt(params.get("max_issues"), 1);
        maxIssues = Math.max(1, Math.min(maxIssues, 5));

        int perPage = toInt(params.get("per_page"), 20);
        perPage = Math.max(1, Math.min(perPage, 100));

        String pipeline = String.valueOf(params.getOrDefault("pipeline", META_EVOLVE_PIPELINE));
        List<Integer> issueNumbers = parseIssueNumbers(
                params.getOrDefault("issue_numbers",
                        params.getOrDefault("issues",
                                params.getOrDefault("issue", params.get("numbers")))));
        if (!issueNumbers.isEmpty()) {
            maxIssues = issueNumbers.size();
        }

        double startIntervalSeconds = toDouble(params.get("start_interval_seconds"), 0.0);
        if (startIntervalSeconds <= 0 && maxIssues > 1) {
            startIntervalSeconds = 1.2;
        }

        IssueRunner.IssueWatchOptions options = new IssueRunner.IssueWatchOptions(
                owner, repo, issueNumbers,
                parseStringTuple(params.get("labels"), List.of("auto-harness")),
                parseStringTuple(params.get("exclude_labels"),
                        List.of("blocked", "wontfix", "needs-discussion")),
                maxIssues, perPage, pipeline,
                toBool(params.get("comment_on_start"), false),
                toBool(params.get("dry_run"), false),
                startIntervalSeconds,
                String.valueOf(params.getOrDefault("max_auto_difficulty", "medium")));

        GitcodeIssueClient client = new GitcodeIssueClient(token);
        // TODO: Wire harness_service adapter to IssueRunner.AutoHarnessTaskService
        // (risk decision 9). For now, pass null harnessService.
        IssueRunner runner = new IssueRunner(client, issueStateStore, null);
        return runner.processIssuesOnce(options);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> listGitcodeIssueStates() {
        List<Map<String, Object>> issues = new ArrayList<>();
        for (Map<String, Object> issue : issueStateStore.list()) {
            Map<String, Object> enriched = new LinkedHashMap<>(issue);
            String taskId = String.valueOf(enriched.getOrDefault("task_id", ""));
            if (!taskId.isEmpty()) {
                Map<String, Object> task = getTaskFromStore(taskId);
                if (task != null) {
                    String taskStatus = String.valueOf(task.getOrDefault("status", ""));
                    enriched.put("task_status", taskStatus);
                    // TODO: Wire taskStore.summarizeTaskProgress(task)
                    // For now, attach empty progress map
                    Map<String, Object> progress = new LinkedHashMap<>();
                    enriched.put("progress", progress);
                    Object prUrl = progress.get("pr_url");
                    if (prUrl != null) {
                        enriched.put("pr_url", prUrl);
                    }

                    String issueStatus = String.valueOf(issue.getOrDefault("status", ""));
                    if (("running".equals(issueStatus) || "task_created".equals(issueStatus))
                            && List.of("success", "failed", "cancelled").contains(taskStatus)) {
                        String newStatus = "success".equals(taskStatus) ? "completed_without_pr" : taskStatus;
                        issueStateStore.update(
                                String.valueOf(issue.getOrDefault("owner", "")),
                                String.valueOf(issue.getOrDefault("repo", "")),
                                toInt(issue.get("number"), 0),
                                Map.of("status", newStatus, "task_status", taskStatus));
                        enriched.put("status", newStatus);
                    }
                } else {
                    enriched.put("task_status", "task_deleted");
                    enriched.put("reason", "任务记录已删除");
                }
            }
            issues.add(enriched);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("issues", issues);
        return result;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> deleteIssueStates(Map<String, Object> params) {
        List<Map<String, Object>> deleted = new ArrayList<>();
        List<Map<String, Object>> rejected = new ArrayList<>();

        List<Integer> issueNumbers = parseIssueNumbers(params.get("issue_numbers"));
        boolean deleteCompleted = toBool(params.get("delete_completed"), false);
        boolean deleteFailed = toBool(params.get("delete_failed"), false);

        List<Map<String, Object>> allIssues = issueStateStore.list();

        List<Map<String, Object>> targets = new ArrayList<>();
        if (!issueNumbers.isEmpty()) {
            for (Map<String, Object> issue : allIssues) {
                int number = toInt(issue.get("number"), 0);
                if (issueNumbers.contains(number)) {
                    targets.add(issue);
                }
            }
        }
        Set<String> terminalStatuses = new HashSet<>(Arrays.asList(
                "success", "pr_created", "completed", "completed_without_pr"));
        Set<String> failedStatuses = new HashSet<>(Arrays.asList("failed", "cancelled"));

        if (deleteCompleted) {
            for (Map<String, Object> issue : allIssues) {
                String status = String.valueOf(issue.getOrDefault("status", ""));
                if (terminalStatuses.contains(status) && !targets.contains(issue)) {
                    targets.add(issue);
                }
            }
        }
        if (deleteFailed) {
            for (Map<String, Object> issue : allIssues) {
                String status = String.valueOf(issue.getOrDefault("status", ""));
                if (failedStatuses.contains(status) && !targets.contains(issue)) {
                    targets.add(issue);
                }
            }
        }

        for (Map<String, Object> issue : targets) {
            int number = toInt(issue.get("number"), 0);
            String owner = String.valueOf(issue.getOrDefault("owner", ""));
            String repo = String.valueOf(issue.getOrDefault("repo", ""));
            String taskId = String.valueOf(issue.getOrDefault("task_id", ""));
            String status = String.valueOf(issue.getOrDefault("status", ""));

            if (RUNNING_STATUSES.contains(status)) {
                if (!taskId.isEmpty() && getTaskFromStore(taskId) == null) {
                    // stale: allow deletion
                } else {
                    Map<String, Object> rej = new LinkedHashMap<>();
                    rej.put("issue", number);
                    rej.put("reason", "任务正在执行中 (status: " + status + ")，运行中的任务不支持删除");
                    rejected.add(rej);
                    continue;
                }
            }

            if (!taskId.isEmpty()) {
                Map<String, Object> task = getTaskFromStore(taskId);
                if (task != null && RUNNING_STATUSES.contains(String.valueOf(task.getOrDefault("status", "")))) {
                    Map<String, Object> rej = new LinkedHashMap<>();
                    rej.put("issue", number);
                    rej.put("reason", "任务正在执行中，运行中的任务不支持删除");
                    rejected.add(rej);
                    continue;
                }
            }

            try {
                issueStateStore.delete(owner, repo, number);
            } catch (Exception ignore) {
                // best effort
            }

            if (!taskId.isEmpty()) {
                try {
                    deleteTaskFromStore(taskId);
                } catch (Exception ignore) {
                    // best effort
                }
            }

            Map<String, Object> del = new LinkedHashMap<>();
            del.put("issue", number);
            del.put("task_id", taskId.isEmpty() ? null : taskId);
            deleted.add(del);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", deleted);
        result.put("rejected", rejected);
        return result;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> refreshIssueMatrix(Map<String, Object> params) {
        String token = resolveAccessToken(params);
        if (token.isEmpty()) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "缺少 GitCode Access Token，请配置 gitcode.access_token 或 GITCODE_ACCESS_TOKEN");
            return err;
        }

        String[] ownerRepo = resolveTargetRepo(params);
        String owner = ownerRepo[0];
        String repo = ownerRepo[1];
        if (owner.isEmpty() || repo.isEmpty()) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "无法解析 GitCode 仓库，请传入 repo=openJiuwen/jiuwenswarm");
            return err;
        }

        boolean forceRefresh = toBool(params.get("force_refresh"), false);
        int page = Math.max(1, toInt(params.get("page"), 1));
        int perPage = Math.max(1, Math.min(toInt(params.get("per_page"), 50), 100));

        List<String> labelsFilter = parseStringTuple(params.get("labels"), new ArrayList<>());
        Set<String> labelsFilterLower = new HashSet<>();
        for (String l : labelsFilter) {
            labelsFilterLower.add(l.toLowerCase());
        }

        Map<String, Object> cachedData = issueMatrixStore.load(owner, repo);
        List<Map<String, Object>> cachedMatrix = (List<Map<String, Object>>) (List<?>)
                cachedData.getOrDefault("matrix", new ArrayList<>());

        if (!forceRefresh && !cachedMatrix.isEmpty()) {
            List<Map<String, Object>> filteredMatrix = cachedMatrix;
            if (!labelsFilterLower.isEmpty()) {
                filteredMatrix = new ArrayList<>();
                for (Map<String, Object> entry : cachedMatrix) {
                    Object labelsObj = entry.get("labels");
                    if (labelsObj instanceof List<?> labels) {
                        boolean match = false;
                        for (Object l : labels) {
                            if (labelsFilterLower.contains(String.valueOf(l).toLowerCase())) {
                                match = true;
                                break;
                            }
                        }
                        if (match) {
                            filteredMatrix.add(entry);
                        }
                    }
                }
            }

            Map<String, Integer> difficultyCounts = new LinkedHashMap<>();
            for (Map<String, Object> entry : filteredMatrix) {
                String diff = String.valueOf(entry.getOrDefault("difficulty", "unclear"));
                difficultyCounts.merge(diff, 1, Integer::sum);
            }

            int total = filteredMatrix.size();
            int startIdx = (page - 1) * perPage;
            int endIdx = Math.min(startIdx + perPage, total);
            List<Map<String, Object>> pageMatrix = startIdx < total
                    ? new ArrayList<>(filteredMatrix.subList(startIdx, endIdx))
                    : new ArrayList<>();

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("owner", owner);
            result.put("repo", repo);
            result.put("total", total);
            result.put("added", 0);
            result.put("removed", 0);
            result.put("updated", 0);
            result.put("difficulty_counts", difficultyCounts);
            result.put("matrix", pageMatrix);
            result.put("has_more", endIdx < total);
            result.put("page", page);
            result.put("per_page", perPage);
            result.put("cached", true);
            result.put("labels_filter", labelsFilter);
            return result;
        }

        // Force refresh
        GitcodeIssueClient client = new GitcodeIssueClient(token);
        Map<Integer, GitcodeIssueClient.GitCodeIssue> apiIssues = client.listAllIssues(
                owner, repo, "open", "updated", "desc", 100, 20);

        Map<Integer, Map<String, Object>> cachedByNumber = new LinkedHashMap<>();
        for (Map<String, Object> entry : cachedMatrix) {
            Object numObj = entry.get("number");
            if (numObj instanceof Number n) {
                cachedByNumber.put(n.intValue(), entry);
            }
        }

        Set<Integer> apiNumbers = apiIssues.keySet();
        Set<Integer> cachedNumbers = cachedByNumber.keySet();

        Set<Integer> addedNumbers = new HashSet<>(apiNumbers);
        addedNumbers.removeAll(cachedNumbers);
        Set<Integer> removedNumbers = new HashSet<>(cachedNumbers);
        removedNumbers.removeAll(apiNumbers);
        Set<Integer> commonNumbers = new HashSet<>(apiNumbers);
        commonNumbers.retainAll(cachedNumbers);

        List<Map<String, Object>> addedEntries = new ArrayList<>();
        for (int number : addedNumbers) {
            GitcodeIssueClient.GitCodeIssue issue = apiIssues.get(number);
            Map<String, Object> assessment = IssueRunner.assessIssueDifficulty(issue);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("number", number);
            entry.put("title", issue.title);
            String body = issue.body;
            entry.put("body", body.length() > 200 ? body.substring(0, 200) : body);
            entry.put("labels", new ArrayList<>(issue.labels));
            entry.put("difficulty", assessment.getOrDefault("level", "unclear"));
            entry.put("updated_at", String.valueOf(issue.raw.getOrDefault("updated_at", "")));
            entry.put("first_seen", nowIso());
            entry.put("last_analyzed", nowIso());
            addedEntries.add(entry);
        }

        List<Map<String, Object>> updatedEntries = new ArrayList<>();
        for (int number : commonNumbers) {
            GitcodeIssueClient.GitCodeIssue issue = apiIssues.get(number);
            Map<String, Object> cachedEntry = cachedByNumber.get(number);
            if (forceRefresh || hasContentChange(issue, cachedEntry)) {
                Map<String, Object> assessment = IssueRunner.assessIssueDifficulty(issue);
                cachedEntry.put("title", issue.title);
                String body = issue.body;
                cachedEntry.put("body", body.length() > 200 ? body.substring(0, 200) : body);
                cachedEntry.put("labels", new ArrayList<>(issue.labels));
                cachedEntry.put("difficulty", assessment.getOrDefault("level", "unclear"));
                cachedEntry.put("updated_at", String.valueOf(issue.raw.getOrDefault("updated_at", "")));
                cachedEntry.put("last_analyzed", nowIso());
                updatedEntries.add(cachedEntry);
            }
        }

        List<Map<String, Object>> newMatrix = new ArrayList<>();
        for (int number : apiNumbers) {
            if (addedNumbers.contains(number)) {
                for (Map<String, Object> entry : addedEntries) {
                    Object numObj = entry.get("number");
                    int num = numObj instanceof Number n ? n.intValue() : 0;
                    if (num == number) {
                        newMatrix.add(entry);
                        break;
                    }
                }
            } else if (commonNumbers.contains(number)) {
                newMatrix.add(cachedByNumber.get(number));
            }
        }

        newMatrix.sort((a, b) -> {
            String aKey = String.valueOf(a.getOrDefault("updated_at", ""));
            String bKey = String.valueOf(b.getOrDefault("updated_at", ""));
            return bKey.compareTo(aKey);
        });

        Map<String, Object> newData = new LinkedHashMap<>();
        newData.put("total_open", newMatrix.size());
        newData.put("matrix", newMatrix);
        issueMatrixStore.save(owner, repo, newData);

        List<Map<String, Object>> filteredMatrix = newMatrix;
        if (!labelsFilterLower.isEmpty()) {
            filteredMatrix = new ArrayList<>();
            for (Map<String, Object> entry : newMatrix) {
                Object labelsObj = entry.get("labels");
                if (labelsObj instanceof List<?> labels) {
                    for (Object l : labels) {
                        if (labelsFilterLower.contains(String.valueOf(l).toLowerCase())) {
                            filteredMatrix.add(entry);
                            break;
                        }
                    }
                }
            }
        }

        Map<String, Integer> difficultyCounts = new LinkedHashMap<>();
        for (Map<String, Object> entry : filteredMatrix) {
            String diff = String.valueOf(entry.getOrDefault("difficulty", "unclear"));
            difficultyCounts.merge(diff, 1, Integer::sum);
        }

        int total = filteredMatrix.size();
        int startIdx = (page - 1) * perPage;
        int endIdx = Math.min(startIdx + perPage, total);
        List<Map<String, Object>> pageMatrix = startIdx < total
                ? new ArrayList<>(filteredMatrix.subList(startIdx, endIdx))
                : new ArrayList<>();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("owner", owner);
        result.put("repo", repo);
        result.put("total", total);
        result.put("added", addedNumbers.size());
        result.put("removed", removedNumbers.size());
        result.put("updated", updatedEntries.size());
        result.put("difficulty_counts", difficultyCounts);
        result.put("matrix", pageMatrix);
        result.put("has_more", endIdx < total);
        result.put("page", page);
        result.put("per_page", perPage);
        result.put("cached", false);
        result.put("labels_filter", labelsFilter);
        return result;
    }

    // ── Helpers ──────────────────────────────────────────────────

    private static String nowIso() {
        return Instant.now().atOffset(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    @SuppressWarnings("unchecked")
    private static boolean hasContentChange(GitcodeIssueClient.GitCodeIssue issue,
                                             Map<String, Object> cached) {
        if (!issue.title.equals(cached.get("title"))) {
            return true;
        }
        Set<String> cachedLabels = new HashSet<>();
        Object cl = cached.get("labels");
        if (cl instanceof List<?> ll) {
            for (Object l : ll) {
                cachedLabels.add(String.valueOf(l));
            }
        }
        Set<String> currentLabels = new HashSet<>(issue.labels);
        if (!cachedLabels.equals(currentLabels)) {
            return true;
        }
        String cachedUpdated = String.valueOf(cached.getOrDefault("updated_at", ""));
        String currentUpdated = String.valueOf(issue.raw.getOrDefault("updated_at", ""));
        if (!currentUpdated.isEmpty() && !cachedUpdated.isEmpty()
                && !currentUpdated.equals(cachedUpdated)) {
            return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> getTaskFromStore(String taskId) {
        // taskStore may be a TaskStore; reflect to call getTask
        try {
            Object result = taskStore.getClass().getMethod("getTask", String.class).invoke(taskStore, taskId);
            return (Map<String, Object>) result;
        } catch (Exception e) {
            return null;
        }
    }

    private boolean deleteTaskFromStore(String taskId) {
        try {
            Object result = taskStore.getClass().getMethod("deleteTask", String.class).invoke(taskStore, taskId);
            return result instanceof Boolean b ? b : false;
        } catch (Exception e) {
            return false;
        }
    }

    private static int toInt(Object v, int def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static double toDouble(Object v, double def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean toBool(Object v, boolean def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(v));
    }
}
