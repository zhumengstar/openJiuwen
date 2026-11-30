/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness.issue_fix;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * GitCode issue ingestion and auto-harness task orchestration.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_harness.issue_fix.issue_runner}.
 *
 * <p>Turns eligible GitCode issues into one-time auto-harness tasks.
 */
public final class IssueRunner {

    private static final Logger LOG = LoggerFactory.getLogger(IssueRunner.class);

    static final Set<String> TERMINAL_RECORD_STATUSES = new HashSet<>(Arrays.asList(
            "pr_created", "completed", "skipped", "needs_human"));
    static final Set<String> IN_FLIGHT_RECORD_STATUSES = new HashSet<>(Arrays.asList(
            "running", "task_created"));
    static final Set<String> RECONCILE_RECORD_STATUSES = new HashSet<>();
    static {
        RECONCILE_RECORD_STATUSES.addAll(IN_FLIGHT_RECORD_STATUSES);
        RECONCILE_RECORD_STATUSES.addAll(Arrays.asList("completed_without_pr", "failed", "skipped"));
    }

    private static final Map<String, Integer> DIFFICULTY_ORDER = new LinkedHashMap<>();
    static {
        DIFFICULTY_ORDER.put("low", 1);
        DIFFICULTY_ORDER.put("medium", 2);
        DIFFICULTY_ORDER.put("high", 3);
        DIFFICULTY_ORDER.put("unclear", 4);
    }

    private final GitcodeIssueClient client;
    private final IssueStateStore stateStore;
    private final AutoHarnessTaskService harnessService;

    /**
     * Service interface for auto-harness task execution (risk decision 9: stubbed).
     */
    public interface AutoHarnessTaskService {

        Map<String, Object> runTask(String query, Object model, String pipeline,
                                     Object optimizationTask, String repoUrl);

        Map<String, Object> getScheduledTaskStatus(String taskId);
    }

    public IssueRunner(GitcodeIssueClient client, IssueStateStore stateStore,
                       AutoHarnessTaskService harnessService) {
        this.client = client;
        this.stateStore = stateStore;
        this.harnessService = harnessService;
    }

    // ── IssueWatchOptions ───────────────────────────────────────

    public static final class IssueWatchOptions {

        public final String owner;
        public final String repo;
        public final List<Integer> issueNumbers;
        public final List<String> labels;
        public final List<String> excludeLabels;
        public final int maxIssues;
        public final int perPage;
        public final String pipeline;
        public final boolean commentOnStart;
        public final boolean dryRun;
        public final double startIntervalSeconds;
        public final String maxAutoDifficulty;

        public IssueWatchOptions(String owner, String repo, List<Integer> issueNumbers,
                                 List<String> labels, List<String> excludeLabels,
                                 int maxIssues, int perPage, String pipeline,
                                 boolean commentOnStart, boolean dryRun,
                                 double startIntervalSeconds, String maxAutoDifficulty) {
            this.owner = owner;
            this.repo = repo;
            this.issueNumbers = issueNumbers;
            this.labels = labels;
            this.excludeLabels = excludeLabels;
            this.maxIssues = maxIssues;
            this.perPage = perPage;
            this.pipeline = pipeline;
            this.commentOnStart = commentOnStart;
            this.dryRun = dryRun;
            this.startIntervalSeconds = startIntervalSeconds;
            this.maxAutoDifficulty = maxAutoDifficulty;
        }
    }

    // ── Query builder ───────────────────────────────────────────

    public static String buildIssueFixQuery(GitcodeIssueClient.GitCodeIssue issue,
                                             String owner, String repo) {
        String issueUrl = !issue.htmlUrl.isEmpty()
                ? issue.htmlUrl
                : "https://gitcode.com/" + owner + "/" + repo + "/issues/" + issue.number;
        String labels = issue.labels.isEmpty() ? "(none)" : String.join(", ", issue.labels);
        String codeRules = CodeRules.formatCodeRulesPrompt();
        return "请自动修复 GitCode Issue #" + issue.number + ".\n\n"
                + "仓库: " + owner + "/" + repo + "\n"
                + "Issue URL: " + issueUrl + "\n"
                + "标题: " + issue.title + "\n"
                + "标签: " + labels + "\n\n"
                + "Issue 内容:\n" + (issue.body.isEmpty() ? "(empty)" : issue.body) + "\n\n"
                + "执行要求:\n"
                + "1. 只修改与该 issue 直接相关的代码和测试。\n"
                + "2. 优先补充或更新能够复现问题的测试。\n"
                + "3. 运行仓库现有的相关测试或最小可行验证命令。\n"
                + "4. 为该 issue 单独提交一个 PR，PR 标题包含 issue #" + issue.number + "。\n"
                + "5. PR 正文必须写明修改方案、验证结果、风险和回滚建议，"
                + "并包含\u201c对应 Issue: #" + issue.number + "\u201d和单独一行\u201cCloses #" + issue.number + "\u201d，"
                + "便于 committer 审核并让 GitCode 自动关联 issue。\n"
                + "6. 如果 issue 信息不足以安全修复，请停止并在日志里说明缺失信息。\n"
                + "7. 严禁把本 issue 修复任务扩展成 auto-harness 框架能力建设、"
                + "调度器改造、IssueStateStore 等流程优化；除非 issue 内容明确要求修改这些文件。\n"
                + "8. 如果发现需要改进 auto-harness 流程才能完成自动化，请在日志中记录为后续建议，"
                + "本 PR 仍必须只包含当前 issue 的产品代码和测试修复。\n"
                + "9. 修复前必须提取 issue 中点名的文件、函数或方法；最终 diff 必须命中这些目标。"
                + "如果已有分支/提交修复的是相似但非同一目标，禁止复用。\n"
                + "10. PR 文案必须基于最终 diff 撰写，函数名、文件名和验证结论不能写成中间尝试内容。\n"
                + "11. 测试代码不得直接访问以单下划线开头的受保护或私有成员；\n"
                + "12. 测试代码也需要满足编程规范约束；"
                + "如果 issue 指向受保护或私有方法，必须通过公开 API、用户可观察行为"
                + "或模块级公共函数间接验证。\n\n"
                + codeRules;
    }

    // ── Helpers ─────────────────────────────────────────────────

    private static Set<String> normalizedLabelSet(GitcodeIssueClient.GitCodeIssue issue) {
        return issue.labels.stream()
                .filter(s -> s != null && !s.strip().isEmpty())
                .map(String::strip)
                .map(String::toLowerCase)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    @SuppressWarnings("unchecked")
    private static String formatPullRequestInfo(List<Map<String, Object>> pulls) {
        if (pulls.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        int limit = Math.min(3, pulls.size());
        for (int i = 0; i < limit; i++) {
            Map<String, Object> pull = pulls.get(i);
            Object stateObj = pull.getOrDefault("state", pull.getOrDefault("status", "unknown"));
            String state = String.valueOf(stateObj).toLowerCase();
            String url = String.valueOf(pull.getOrDefault("html_url", pull.getOrDefault("url", "")));
            Object numberObj = pull.getOrDefault("number", pull.getOrDefault("id", ""));
            boolean merged = Boolean.TRUE.equals(pull.get("merged"))
                    || "merged".equals(String.valueOf(pull.get("merge_status")));
            String status = (merged || "merged".equals(state)) ? "merged" : state;
            if (!url.isEmpty()) {
                parts.add("PR #" + numberObj + " (" + status + "): " + url);
            }
        }
        return String.join("; ", parts);
    }

    // ── Difficulty assessment ────────────────────────────────────

    private static final List<String> UNCLEAR_MARKERS = Arrays.asList(
            "待补充", "不清楚", "无法复现", "偶现", "看情况", "需要讨论",
            "tbd", "todo", "not sure", "unclear", "unknown");

    private static final List<String> HIGH_IMPACT_MARKERS = Arrays.asList(
            "架构", "重构", "安全", "漏洞", "权限", "认证", "鉴权", "协议", "兼容", "迁移",
            "数据库", "并发", "性能优化", "token消耗", "全局",
            "framework", "architecture", "refactor", "security", "auth", "permission",
            "migration", "concurrency", "performance");

    private static final List<String> COMPLEX_MARKERS = Arrays.asList(
            "设计思路", "新增", "支持", "多端", "前端配置", "后端", "api", "sdk", "mcp",
            "大模型", "上下文", "feature", "frontend", "backend", "protocol", "integration");

    private static final Pattern FILE_PATH_PATTERN = Pattern.compile(
            "(?:^|[\\s`\"'（(])((?:jiuwenswarm|tests|openjiuwen|src|packages)/[^\\s`\"'，,。)）]+)");

    /**
     * Conservative, explainable issue-fix difficulty assessment.
     */
    public static Map<String, Object> assessIssueDifficulty(
            GitcodeIssueClient.GitCodeIssue issue) {
        String title = issue.title;
        String body = issue.body;
        Set<String> labels = normalizedLabelSet(issue);
        String text = title + "\n" + body;
        String lower = text.toLowerCase();
        List<String> reasons = new ArrayList<>();
        int score = 0;

        int bodyLen = body.strip().length();
        if (bodyLen < 80) {
            score += 4;
            reasons.add("issue 描述过短，缺少可执行细节");
        } else if (bodyLen < 220) {
            score += 1;
            reasons.add("issue 描述较短，可能需要额外判断");
        }

        for (String marker : UNCLEAR_MARKERS) {
            if (lower.contains(marker)) {
                score += 4;
                reasons.add("描述包含不确定/待讨论信号");
                break;
            }
        }

        List<String> impactHits = new ArrayList<>();
        for (String marker : HIGH_IMPACT_MARKERS) {
            if (lower.contains(marker)) {
                impactHits.add(marker);
            }
        }
        if (!impactHits.isEmpty()) {
            score += Math.min(5, impactHits.size() * 2);
            reasons.add("疑似影响面较大: " + String.join(", ",
                    impactHits.subList(0, Math.min(4, impactHits.size()))));
        }

        List<String> complexHits = new ArrayList<>();
        for (String marker : COMPLEX_MARKERS) {
            if (lower.contains(marker)) {
                complexHits.add(marker);
            }
        }
        if (complexHits.size() >= 3) {
            score += 2;
            reasons.add("涉及多个功能点/模块: " + String.join(", ",
                    complexHits.subList(0, Math.min(4, complexHits.size()))));
        }

        if (labels.contains("feature") || labels.contains("enhancement")) {
            score += 2;
            reasons.add("feature 类 issue，默认比 bug 修复风险更高");
        }
        if (labels.stream().anyMatch(s -> List.of("bug", "good-first-issue", "easy").contains(s))) {
            score -= 1;
        }
        if (labels.stream().anyMatch(s -> List.of("needs-discussion", "blocked", "wontfix").contains(s))) {
            score += 5;
            reasons.add("存在阻塞/需讨论标签");
        }

        Matcher fm = FILE_PATH_PATTERN.matcher(text);
        Set<String> mentionedFiles = new HashSet<>();
        while (fm.find()) {
            mentionedFiles.add(fm.group(1));
        }
        if (mentionedFiles.size() >= 5) {
            score += 2;
            reasons.add("描述涉及较多文件路径: " + mentionedFiles.size() + " 个");
        }

        String level;
        if (score >= 7) {
            level = "high";
        } else if (score >= 3) {
            level = "medium";
        } else {
            level = "low";
        }
        if (bodyLen < 80 || lower.contains("不清楚") || lower.contains("unclear")
                || lower.contains("unknown") || lower.contains("待补充")) {
            if (score >= 4) {
                level = "unclear";
            }
        }
        if (reasons.isEmpty()) {
            reasons.add("描述较明确，影响面看起来可控");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("level", level);
        result.put("score", score);
        result.put("reasons", reasons);
        result.put("needs_human", DIFFICULTY_ORDER.getOrDefault(level, 99) > DIFFICULTY_ORDER.get("medium"));
        return result;
    }

    private static boolean isDifficultyWithinLimit(Map<String, Object> assessment, String maxLevel) {
        String level = String.valueOf(assessment.getOrDefault("level", "unclear"));
        return DIFFICULTY_ORDER.getOrDefault(level, 99) <= DIFFICULTY_ORDER.getOrDefault(maxLevel, 2);
    }

    // ── PR URL extraction ───────────────────────────────────────

    private static final Pattern PR_NUMBER_PATTERN =
            Pattern.compile("/(?:pulls|pull_requests|merge_requests)/(\\d+)(?:\\D|$)");

    private static Integer extractPullRequestNumberFromUrl(String url) {
        Matcher m = PR_NUMBER_PATTERN.matcher(url);
        if (!m.find()) {
            return null;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static final Pattern GITCODE_URL_PATTERN =
            Pattern.compile("https://gitcode\\.com/[^\\s)>\"]+");
    private static final Pattern PR_PATH_CHECK =
            Pattern.compile("/(?:pulls|pull_requests|merge_requests)/\\d+");

    @SuppressWarnings("unchecked")
    private static Map<String, Object> buildPullRequestRecordFromUrl(String url) {
        url = url.strip();
        if (!url.startsWith("https://gitcode.com/")) {
            return null;
        }
        if (url.contains("/merge_requests/new?")) {
            return null;
        }
        if (!PR_PATH_CHECK.matcher(url).find()) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("html_url", url);
        result.put("url", url);
        Integer number = extractPullRequestNumberFromUrl(url);
        if (number != null) {
            result.put("number", number);
        }
        return result;
    }

    /**
     * Find a real PR/MR URL in the latest scheduled task log.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> findPullRequestInTaskLog(Map<String, Object> task) {
        if (task == null) {
            return null;
        }
        Object historyObj = task.get("execution_history");
        if (!(historyObj instanceof List<?> historyRaw)) {
            return null;
        }
        List<Map<String, Object>> history = (List<Map<String, Object>>) (List<?>) historyRaw;
        history.sort((a, b) -> {
            String aKey = String.valueOf(a.getOrDefault("completed_at", a.getOrDefault("started_at", "")));
            String bKey = String.valueOf(b.getOrDefault("completed_at", b.getOrDefault("started_at", "")));
            return bKey.compareTo(aKey);
        });
        for (Map<String, Object> record : history) {
            Path logPath = Path.of(String.valueOf(record.getOrDefault("log_path", "")));
            if (!Files.isRegularFile(logPath)) {
                continue;
            }
            List<String> lines;
            try {
                lines = Files.readAllLines(logPath, StandardCharsets.UTF_8);
            } catch (Exception e) {
                continue;
            }
            for (int i = lines.size() - 1; i >= 0; i--) {
                String line = lines.get(i);
                try {
                    Map<String, Object> entry = com.openjiuwen.swarm.common.Json.parseMap(line);
                    if (entry == null) {
                        continue;
                    }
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
                    if (messagesObj instanceof List<?> ml) {
                        for (Object m : ml) {
                            if (m != null) {
                                textParts.add(String.valueOf(m));
                            }
                        }
                    }
                    for (String text : textParts) {
                        Matcher um = GITCODE_URL_PATTERN.matcher(text);
                        while (um.find()) {
                            Map<String, Object> pr = buildPullRequestRecordFromUrl(um.group());
                            if (pr != null) {
                                return pr;
                            }
                        }
                    }
                } catch (Exception ignore) {
                    // skip invalid lines
                }
            }
        }
        return null;
    }

    // ── Record helpers ──────────────────────────────────────────

    private Map<String, Object> recordSkippedIssue(
            IssueWatchOptions options, GitcodeIssueClient.GitCodeIssue issue, String reason) {
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("status", "skipped");
        updates.put("title", issue.title);
        updates.put("reason", reason);
        stateStore.update(options.owner, options.repo, issue.number, updates);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("issue", issue.number);
        result.put("status", "skipped");
        result.put("reason", reason);
        return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> recordIssueNeedsHuman(
            IssueWatchOptions options, GitcodeIssueClient.GitCodeIssue issue,
            Map<String, Object> assessment) {
        List<String> reasonsList = (List<String>) (List<?>) assessment.getOrDefault("reasons", new ArrayList<>());
        String reason = "需要人工修复: " + String.join("；", reasonsList);
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("status", "needs_human");
        updates.put("title", issue.title);
        updates.put("reason", reason);
        updates.put("difficulty", assessment);
        updates.put("human_label", "needs-human");
        stateStore.update(options.owner, options.repo, issue.number, updates);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("issue", issue.number);
        result.put("status", "needs_human");
        result.put("reason", reason);
        result.put("difficulty", assessment);
        result.put("human_label", "needs-human");
        return result;
    }

    // ── Reconcile ───────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> reconcile(IssueWatchOptions options) {
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> record : stateStore.list()) {
            if (!options.owner.equals(String.valueOf(record.get("owner")))
                    || !options.repo.equals(String.valueOf(record.get("repo")))) {
                continue;
            }
            String status = String.valueOf(record.getOrDefault("status", ""));
            if (!RECONCILE_RECORD_STATUSES.contains(status)) {
                continue;
            }
            int number = toInt(record.get("number"), 0);
            if (number <= 0) {
                continue;
            }

            if ("skipped".equals(status)) {
                try {
                    GitcodeIssueClient.GitCodeIssue issue = client.getIssue(
                            options.owner, options.repo, number);
                    if ("closed".equals(String.valueOf(issue.raw.get("state")))) {
                        Map<String, Object> updates = new LinkedHashMap<>();
                        updates.put("status", "skipped");
                        updates.put("reason", "issue已关闭");
                        Map<String, Object> updated = stateStore.update(
                                options.owner, options.repo, number, updates);
                        results.add(updated);
                    }
                } catch (Exception e) {
                    LOG.warn("[GitCodeIssueRunner] get issue failed, issue number: {}", number);
                }
                continue;
            }

            String taskId = String.valueOf(record.getOrDefault("task_id", ""));
            Map<String, Object> task = taskId.isEmpty() ? null
                    : harnessService.getScheduledTaskStatus(taskId);
            String taskStatus = task != null ? String.valueOf(task.getOrDefault("status", "")) : "";
            List<Map<String, Object>> pulls = client.listIssuePullRequests(
                    options.owner, options.repo, number);
            Map<String, Object> fallbackPr = findPullRequestInTaskLog(task);

            if (!pulls.isEmpty() || fallbackPr != null) {
                Map<String, Object> first = !pulls.isEmpty() ? pulls.get(0)
                        : (fallbackPr != null ? fallbackPr : new LinkedHashMap<>());
                Map<String, Object> updates = new LinkedHashMap<>();
                updates.put("status", "pr_created");
                updates.put("task_status", taskStatus);
                updates.put("pr_source", !pulls.isEmpty() ? "gitcode_issue_links" : "auto_harness_log");
                updates.put("pr_number", first.getOrDefault("number", first.get("id")));
                updates.put("pr_url", first.getOrDefault("html_url", first.get("url")));
                Map<String, Object> updated = stateStore.update(
                        options.owner, options.repo, number, updates);
                results.add(updated);
            } else if (List.of("success", "failed", "cancelled").contains(taskStatus)) {
                String newStatus = "success".equals(taskStatus) ? "completed_without_pr" : taskStatus;
                Map<String, Object> updates = new LinkedHashMap<>();
                updates.put("status", newStatus);
                updates.put("task_status", taskStatus);
                Map<String, Object> updated = stateStore.update(
                        options.owner, options.repo, number, updates);
                results.add(updated);
            } else if (!taskId.isEmpty() && task == null) {
                stateStore.delete(options.owner, options.repo, number);
                Map<String, Object> deleted = new LinkedHashMap<>();
                deleted.put("deleted", true);
                deleted.put("number", number);
                results.add(deleted);
            }
        }
        return results;
    }

    // ── Process issues once ─────────────────────────────────────

    @SuppressWarnings("unchecked")
    public Map<String, Object> processIssuesOnce(IssueWatchOptions options) {
        List<Map<String, Object>> reconciled = reconcile(options);
        List<Map<String, Object>> started = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();

        List<GitcodeIssueClient.GitCodeIssue> issues = new ArrayList<>();
        if (options.issueNumbers != null && !options.issueNumbers.isEmpty()) {
            for (int number : options.issueNumbers) {
                GitcodeIssueClient.GitCodeIssue issue = client.getIssue(
                        options.owner, options.repo, number);
                if ("closed".equals(String.valueOf(issue.raw.get("state")))) {
                    skipped.add(recordSkippedIssue(options, issue, "issue已关闭"));
                } else {
                    issues.add(issue);
                }
            }
        } else {
            issues = client.listIssues(options.owner, options.repo, "open",
                    options.labels, "updated", "desc", 1, options.perPage);
        }

        Set<String> requiredLabels = options.labels.stream()
                .filter(s -> s != null && !s.isEmpty())
                .map(String::toLowerCase)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> blockedLabels = options.excludeLabels.stream()
                .filter(s -> s != null && !s.isEmpty())
                .map(String::toLowerCase)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        int maxIssues = (options.issueNumbers != null && !options.issueNumbers.isEmpty())
                ? options.issueNumbers.size() : options.maxIssues;

        for (int index = 0; index < issues.size(); index++) {
            GitcodeIssueClient.GitCodeIssue issue = issues.get(index);
            if (started.size() >= maxIssues) {
                break;
            }
            if (issue.number <= 0) {
                continue;
            }

            Set<String> labels = normalizedLabelSet(issue);
            if ((options.issueNumbers == null || options.issueNumbers.isEmpty())
                    && !requiredLabels.isEmpty()
                    && !requiredLabels.stream().allMatch(labels::contains)) {
                skipped.add(recordSkippedIssue(options, issue, "missing required labels"));
                continue;
            }
            if (labels.stream().anyMatch(blockedLabels::contains)) {
                skipped.add(recordSkippedIssue(options, issue, "excluded label present"));
                continue;
            }

            Map<String, Object> previous = stateStore.get(options.owner, options.repo, issue.number);
            String previousStatus = previous != null ? String.valueOf(previous.getOrDefault("status", "")) : "";
            Set<String> skipSet = new HashSet<>();
            skipSet.addAll(TERMINAL_RECORD_STATUSES);
            skipSet.addAll(IN_FLIGHT_RECORD_STATUSES);
            if (skipSet.contains(previousStatus)) {
                Map<String, Object> sk = new LinkedHashMap<>();
                sk.put("issue", issue.number);
                sk.put("status", "skipped");
                sk.put("reason", previousStatus);
                skipped.add(sk);
                continue;
            }
            if ("completed_without_pr".equals(previousStatus)) {
                Map<String, Object> sk = new LinkedHashMap<>();
                sk.put("issue", issue.number);
                sk.put("status", "skipped");
                sk.put("reason", previousStatus);
                skipped.add(sk);
                continue;
            }

            List<Map<String, Object>> pulls = client.listIssuePullRequests(
                    options.owner, options.repo, issue.number);
            if (!pulls.isEmpty()) {
                String prInfo = formatPullRequestInfo(pulls);
                skipped.add(recordSkippedIssue(options, issue, "issue 已有关联 PR: " + prInfo));
                continue;
            }

            Map<String, Object> assessment = assessIssueDifficulty(issue);
            if (!isDifficultyWithinLimit(assessment, options.maxAutoDifficulty)) {
                skipped.add(recordIssueNeedsHuman(options, issue, assessment));
                continue;
            }

            String query = buildIssueFixQuery(issue, options.owner, options.repo);
            String repoUrl = "https://gitcode.com/" + options.owner + "/" + options.repo + ".git";
            Map<String, Object> task = TaskFactory.buildIssueFixTask(issue.number, query);

            if (options.dryRun) {
                Map<String, Object> dr = new LinkedHashMap<>();
                dr.put("issue", issue.number);
                dr.put("status", "dry_run");
                dr.put("query", query);
                dr.put("difficulty", assessment);
                started.add(dr);
                continue;
            }

            Map<String, Object> runningUpdates = new LinkedHashMap<>();
            runningUpdates.put("status", "running");
            runningUpdates.put("title", issue.title);
            runningUpdates.put("issue_url", issue.htmlUrl);
            runningUpdates.put("labels", new ArrayList<>(issue.labels));
            runningUpdates.put("pipeline", options.pipeline);
            runningUpdates.put("difficulty", assessment);
            stateStore.update(options.owner, options.repo, issue.number, runningUpdates);

            Map<String, Object> result = harnessService.runTask(
                    query, null, options.pipeline, task, repoUrl);
            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put("status", "task_created");
            updates.put("task_id", result.get("task_id"));
            updates.put("task_message", result.get("message"));
            if (result.get("error") != null) {
                updates.put("status", "failed");
                updates.put("last_error", result.get("error"));
            }
            Map<String, Object> record = stateStore.update(
                    options.owner, options.repo, issue.number, updates);

            if (options.commentOnStart && result.get("error") == null) {
                client.createIssueComment(options.owner, options.repo, issue.number,
                        "auto-harness 已开始处理该 issue，任务 ID: " + result.get("task_id"));
            }
            started.add(record);

            if (options.startIntervalSeconds > 0
                    && index < issues.size() - 1
                    && started.size() < maxIssues) {
                try {
                    Thread.sleep((long) (options.startIntervalSeconds * 1000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("owner", options.owner);
        result.put("repo", options.repo);
        result.put("fetched", issues.size());
        result.put("started", started);
        result.put("skipped", skipped);
        result.put("reconciled", reconciled);
        return result;
    }

    // ── Utility ──────────────────────────────────────────────────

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
}
