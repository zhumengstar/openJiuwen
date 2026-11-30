/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.message_handler;

import com.openjiuwen.swarm.common.Config;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Prompt builders for /review and /security-review slash commands.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.gateway.message_handler.prompts} package:
 * <ul>
 *   <li>{@code __init__.py} — {@code response_language_line()}</li>
 *   <li>{@code review_prompt.py} — {@code build_review_prompt(pr_arg)}</li>
 *   <li>{@code security_review_prompt.py} — {@code build_security_review_prompt(extra_arg, cwd)}</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class Prompts {

    private Prompts() {
    }

    private static final Logger LOG = LoggerFactory.getLogger(Prompts.class);

    // ── response_language_line ───────────────────────────────────

    /**
     * Generate the Agent reply language directive based on config {@code preferred_language}.
     *
     * <p>Mirrors Python's {@code response_language_line()}. Reads {@code preferred_language}
     * from config; defaults to {@code "zh"}; anything other than {@code "en"} → Chinese.
     *
     * @return language directive line
     * @since 0.2.5
     */
    public static String responseLanguageLine() {
        String lang = String.valueOf(Config.getConfig().get("preferred_language")).strip().toLowerCase();
        if (lang.isEmpty()) {
            lang = "zh";
        }
        if (!"en".equals(lang)) {
            lang = "zh";
        }
        return "zh".equals(lang) ? "Respond in Chinese (simplified)." : "Respond in English.";
    }

    // ── build_review_prompt ─────────────────────────────────────

    /**
     * Build the /review prompt, instructing the Agent to use gh CLI for PR review.
     *
     * <p>Mirrors Python's {@code build_review_prompt(pr_arg)}. gh-only, args pass-through,
     * always includes a {@code PR number:} line; no git/gh pre-check. Output language from config.
     *
     * @param prArg PR number, URL, or free text (nullable/empty = show PR list)
     * @return the review prompt
     * @since 0.2.5
     */
    public static String buildReviewPrompt(String prArg) {
        String args = prArg != null ? prArg.strip() : "";
        String langLine = responseLanguageLine();
        return """
                You are an expert code reviewer. Follow these steps:

                1. If no PR number is provided in the args, run `gh pr list` to show open PRs
                2. If a PR number is provided, run `gh pr view <number>` to get PR details
                3. Run `gh pr diff <number>` to get the diff
                4. Analyze the changes and provide a thorough code review that includes:
                   - Overview of what the PR does
                   - Analysis of code quality and style
                   - Specific suggestions for improvements
                   - Any potential issues or risks

                Keep your review concise but thorough. Focus on:
                - Code correctness
                - Following project conventions
                - Performance implications
                - Test coverage
                - Security considerations

                Format your review with clear sections and bullet points.

                %s
                PR number: %s""".formatted(langLine, args);
    }

    // ── build_security_review_prompt ────────────────────────────

    /** Exception raised when a pre-exec git command exits non-zero. */
    public static final class GitPreExecError extends RuntimeException {
        public GitPreExecError(String message) {
            super(message);
        }
    }

    /** The 4 pre-exec read-only git commands. */
    private record GitCommand(String label, List<String> args) {
    }

    private static final List<GitCommand> SECURITY_REVIEW_GIT_COMMANDS = List.of(
            new GitCommand("GIT STATUS", List.of("status")),
            new GitCommand("FILES MODIFIED", List.of("diff", "--name-only", "origin/HEAD...")),
            new GitCommand("COMMITS", List.of("log", "--no-decorate", "origin/HEAD...")),
            new GitCommand("DIFF CONTENT", List.of("diff", "origin/HEAD...")));

    /**
     * Pre-execute the 4 read-only git commands in {@code cwd}; throw on non-zero exit.
     */
    private static Map<String, String> runSecurityReviewGit(String cwd) {
        Map<String, String> outputs = new LinkedHashMap<>();
        for (GitCommand cmd : SECURITY_REVIEW_GIT_COMMANDS) {
            List<String> fullCmd = new ArrayList<>();
            fullCmd.add("git");
            fullCmd.add("-C");
            fullCmd.add(cwd != null ? cwd : ".");
            fullCmd.addAll(cmd.args());
            try {
                Process process = new ProcessBuilder(fullCmd)
                        .redirectErrorStream(false)
                        .start();
                String stdout = readStream(process.getInputStream());
                String stderr = readStream(process.getErrorStream());
                if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
                    process.destroyForcibly();
                    throw new GitPreExecError("git " + String.join(" ", cmd.args())
                            + " failed (exit " + (process.exitValue() != 0 ? process.exitValue() : "timeout")
                            + "): " + stderr.strip());
                }
                outputs.put(cmd.label(), stdout);
            } catch (IOException e) {
                throw new GitPreExecError("git " + String.join(" ", cmd.args())
                        + " io error: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new GitPreExecError("git " + String.join(" ", cmd.args()) + " interrupted");
            }
        }
        return outputs;
    }

    private static String readStream(java.io.InputStream is) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append(line);
            }
        }
        return sb.toString();
    }

    /** Fallback intro when no repo context (cwd=null). */
    private static final String SECURITY_REVIEW_INTRO_FALLBACK = """
            You are a senior security engineer conducting a focused security review of the changes on this branch.

            Gather context by running these git commands:

            1. Run `git status` for GIT STATUS
            2. Run `git diff --name-only origin/HEAD...` for FILES MODIFIED
            3. Run `git log --no-decorate origin/HEAD...` for COMMITS
            4. Run `git diff origin/HEAD...` for DIFF CONTENT

            Review the complete diff from step 4. This contains all code changes on the current branch.""";

    /**
     * Build the inlined intro from pre-executed git command outputs.
     */
    private static String buildInlinedIntro(Map<String, String> gitOutputs) {
        List<String> blocks = new ArrayList<>();
        blocks.add("You are a senior security engineer conducting a focused security review "
                + "of the changes on this branch.");
        blocks.add("");
        for (GitCommand cmd : SECURITY_REVIEW_GIT_COMMANDS) {
            blocks.add(cmd.label() + ":");
            blocks.add("");
            blocks.add("```");
            String out = gitOutputs.getOrDefault(cmd.label(), "").strip();
            blocks.add(out);
            blocks.add("```");
            blocks.add("");
        }
        blocks.add("Review the complete diff above. This contains all code changes on this current branch.");
        return String.join("\n", blocks);
    }

    private static final String SECURITY_REVIEW_BODY_TAIL = """
            OBJECTIVE:
            Perform a security-focused code review to identify HIGH-CONFIDENCE security vulnerabilities that could have real exploitation potential. This is not a general code review - focus ONLY on security implications newly added by this PR. Do not comment on existing security concerns.

            CRITICAL INSTRUCTIONS:
            1. MINIMIZE FALSE POSITIVES: Only flag issues where you're >80% confident of actual exploitability
            2. AVOID NOISE: Skip theoretical issues, style concerns, or low-impact findings
            3. FOCUS ON IMPACT: Prioritize vulnerabilities that could lead to unauthorized access, data breaches, or system compromise
            4. EXCLUSIONS: Do NOT report the following issue types:
               - Denial of Service (DOS) vulnerabilities, even if they allow service disruption
               - Secrets or sensitive data stored on disk (these are handled by other processes)
               - Rate limiting or resource exhaustion issues

            SECURITY CATEGORIES TO EXAMINE:

            **Input Validation Vulnerabilities:**
            - SQL injection via unsanitized user input
            - Command injection in system calls or subprocesses
            - XXE injection in XML parsing
            - Template injection in templating engines
            - NoSQL injection in database queries
            - Path traversal in file operations

            **Authentication & Authorization Issues:**
            - Authentication bypass logic
            - Privilege escalation paths
            - Session management flaws
            - JWT token vulnerabilities
            - Authorization logic bypasses

            **Crypto & Secrets Management:**
            - Hardcoded API keys, passwords, or tokens
            - Weak cryptographic algorithms or implementations
            - Improper key storage or management
            - Cryptographic randomness issues
            - Certificate validation bypasses

            **Injection & Code Execution:**
            - Remote code execution via deserialization
            - Pickle injection in Python
            - YAML deserialization vulnerabilities
            - Eval injection in dynamic code execution
            - XSS vulnerabilities in web applications (reflected, stored, DOM-based)

            **Data Exposure:**
            - Sensitive data logging or storage
            - PII handling violations
            - API endpoint data leakage
            - Debug information exposure

            Additional notes:
            - Even if something is only exploitable from the local network, it can still be a HIGH severity issue

            ANALYSIS METHODOLOGY:

            Phase 1 - Repository Context Research (Use file search tools):
            - Identify existing security frameworks and libraries in use
            - Look for established secure coding patterns in the codebase
            - Examine existing sanitization and validation patterns
            - Understand the project's security model and threat model

            Phase 2 - Comparative Analysis:
            - Compare new code changes against existing security patterns
            - Identify deviations from established secure practices
            - Look for inconsistent security implementations
            - Flag code that introduces new attack surfaces

            Phase 3 - Vulnerability Assessment:
            - Examine each modified file for security implications
            - Trace data flow from user inputs to sensitive operations
            - Look for privilege boundaries being crossed unsafely
            - Identify injection points and unsafe deserialization

            REQUIRED OUTPUT FORMAT:

            You MUST output your findings in markdown. The markdown output should contain the file, line number, severity, category (e.g. `sql_injection` or `xss`), description, exploit scenario, and fix recommendation.

            For example:

            # Vuln 1: XSS: `foo.py:42`

            * Severity: High
            * Description: User input from `username` parameter is directly interpolated into HTML without escaping, allowing reflected XSS attacks
            * Exploit Scenario: Attacker crafts URL like /bar?q=<script>alert(document.cookie)</script> to execute JavaScript in victim's browser, enabling session hijacking or data theft
            * Recommendation: Use Flask's escape() function or Jinja2 templates with auto-escaping enabled for all user inputs rendered in HTML

            SEVERITY GUIDELINES:
            - **HIGH**: Directly exploitable vulnerabilities leading to RCE, data breach, or authentication bypass
            - **MEDIUM**: Vulnerabilities requiring specific conditions but with significant impact
            - **LOW**: Defense-in-depth issues or lower-impact vulnerabilities

            CONFIDENCE SCORING:
            - 0.9-1.0: Certain exploit path identified, tested if possible
            - 0.8-0.9: Clear vulnerability pattern with known exploitation methods
            - 0.7-0.8: Suspicious pattern requiring specific conditions to exploit
            - Below 0.7: Don't report (too speculative)

            FINAL REMINDER:
            Focus on HIGH and MEDIUM findings only. Better to miss some theoretical issues than flood the report with false positives. Each finding should be something a security engineer would confidently raise in a PR review.

            FALSE POSITIVE FILTERING:

            > You do not need to run commands to reproduce the vulnerability, just read the code to determine if it is a real vulnerability. Do not use the bash tool or write to any files.
            >
            > HARD EXCLUSIONS - Automatically exclude findings matching these patterns:
            > 1. Denial of Service (DOS) vulnerabilities or resource exhaustion attacks.
            > 2. Secrets or credentials stored on disk if they are otherwise secured.
            > 3. Rate limiting concerns or service overload scenarios.
            > 4. Memory consumption or CPU exhaustion issues.
            > 5. Lack of input validation on non-security-critical fields without proven security impact.
            > 6. Input sanitization concerns for GitHub Action workflows unless they are clearly triggerable via untrusted input.
            > 7. A lack of hardening measures. Code is not expected to implement all security best practices, only flag concrete vulnerabilities.
            > 8. Race conditions or timing attacks that are theoretical rather than practical issues. Only report a race condition if it is concretely problematic.
            > 9. Vulnerabilities related to outdated third-party libraries. These are managed separately and should not be reported here.
            > 10. Memory safety issues such as buffer overflows or use-after-free-vulnerabilities are impossible in rust. Do not report memory safety issues in rust or any other memory safe languages.
            > 11. Files that are only unit tests or only used as part of running tests.
            > 12. Log spoofing concerns. Outputting un-sanitized user input to logs is not a vulnerability.
            > 13. SSRF vulnerabilities that only control the path. SSRF is only a concern if it can control the host or protocol.
            > 14. Including user-controlled content in AI system prompts is not a vulnerability.
            > 15. Regex injection. Injecting untrusted content into a regex is not a vulnerability.
            > 16. Regex DOS concerns.
            > 16. Insecure documentation. Do not report any findings in documentation files such as markdown files.
            > 17. A lack of audit logs is not a vulnerability.
            >
            > PRECEDENTS -
            > 1. Logging high value secrets in plaintext is a vulnerability. Logging URLs is assumed to be safe.
            > 2. UUIDs can be assumed to be unguessable and do not need to be validated.
            > 3. Environment variables and CLI flags are trusted values. Attackers are generally not able to modify them in a secure environment. Any attack that relies on controlling an environment variable is invalid.
            > 4. Resource management issues such as memory or file descriptor leaks are not valid.
            > 5. Subtle or low impact web vulnerabilities such as tabnabbing, XS-Leaks, prototype pollution, and open redirects should not be reported unless they are extremely high confidence.
            > 6. React and Angular are generally secure against XSS. These frameworks do not need to sanitize or escape user input unless it is using dangerouslySetInnerHTML, bypassSecurityTrustHtml, or similar methods. Do not report XSS vulnerabilities in React or Angular components or tsx files unless they are using unsafe methods.
            > 7. Most vulnerabilities in github action workflows are not exploitable in practice. Before validating a github action workflow vulnerability ensure it is concrete and has a very specific attack path.
            > 8. A lack of permission checking or authentication in client-side JS/TS code is not a vulnerability. Client-side code is not trusted and does not need to implement these checks, they are handled on the server-side. The same applies to all flows that send untrusted data to the backend, the backend is responsible for validating and sanitizing all inputs.
            > 9. Only include MEDIUM findings if they are obvious and concrete issues.
            > 10. Most vulnerabilities in ipython notebooks (*.ipynb files) are not exploitable in practice. Before validating a notebook vulnerability ensure it is concrete and has a very specific attack path where untrusted input can trigger the vulnerability.
            > 11. Logging non-PII data is not a vulnerability even if the data may be sensitive. Only report logging vulnerabilities if they expose sensitive information such as secrets, passwords, or personally identifiable information (PII).
            > 12. Command injection vulnerabilities in shell scripts are generally not exploitable in practice since shell scripts generally do not run with untrusted user input. Only report command injection vulnerabilities in shell scripts if they are concrete and have a very specific attack path for untrusted input.
            >
            > SIGNAL QUALITY CRITERIA - For remaining findings, assess:
            > 1. Is there a concrete, exploitable vulnerability with a clear attack path?
            > 2. Does this represent a real security risk vs theoretical best practice?
            > 3. Are there specific code locations and reproduction steps?
            > 4. Would this finding be actionable for a security team?
            >
            > For each finding, assign a confidence score from 1-10:
            > - 1-3: Low confidence, likely false positive or noise
            > - 4-6: Medium confidence, needs investigation
            > - 7-10: High confidence, likely true vulnerability

            START ANALYSIS:

            Begin your analysis now. Do this in 3 steps:

            1. Use a sub-task to identify vulnerabilities. Use the repository exploration tools to understand the codebase context, then analyze the PR changes for security implications. In the prompt for this sub-task, include all of the above.
            2. Then for each vulnerability identified by the above sub-task, create a new sub-task to filter out false-positives. Launch these sub-tasks as parallel sub-tasks. In the prompt for these sub-tasks, include everything in the "FALSE POSITIVE FILTERING" instructions.
            3. Filter out any vulnerabilities where the sub-task reported a confidence less than 8.

            Your final reply must contain the markdown report and nothing else.""";

    /**
     * Build the /security-review prompt.
     *
     * <p>Mirrors Python's {@code build_security_review_prompt(extra_arg, cwd)}. When {@code cwd} points to a
     * repo, pre-executes 4 read-only git commands and inlines their output into the prompt. Any non-zero exit
     * throws {@link GitPreExecError}, aborting the /security-review. When {@code cwd} is null, uses the fallback
     * instructional prompt.
     *
     * @param extraArg optional additional instructions (nullable/empty = none)
     * @param cwd working directory of the repo (null = no repo context, uses fallback)
     * @return the security review prompt
     * @throws GitPreExecError if a pre-exec git command fails
     * @since 0.2.5
     */
    public static String buildSecurityReviewPrompt(String extraArg, String cwd) {
        String args = extraArg != null ? extraArg.strip() : "";
        String langLine = responseLanguageLine();
        String intro;
        if (cwd == null) {
            intro = SECURITY_REVIEW_INTRO_FALLBACK;
        } else {
            Map<String, String> gitOutputs = runSecurityReviewGit(cwd);
            intro = buildInlinedIntro(gitOutputs);
        }
        List<String> parts = new ArrayList<>();
        parts.add(intro);
        parts.add("");
        parts.add(SECURITY_REVIEW_BODY_TAIL);
        parts.add("");
        parts.add(langLine);
        if (!args.isEmpty()) {
            parts.add("");
            parts.add("Additional instructions: " + args);
        }
        return String.join("\n", parts);
    }
}
