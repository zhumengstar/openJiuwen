/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * start-backend.sh 的 env 装配回归测试。
 *
 * 背景（P0 缺陷）：旧版脚本把 .env 的 WEALTH_API_TOKEN（Bank CRM 数据面 JWT，Python 侧 MCP server
 * 消费）错映射为 WEALTHPILOT_API_TOKEN（前端鉴权 token，Python config.py 的 api_token）。真实 .env
 * 不含 WEALTHPILOT_API_TOKEN，前端 api.ts 默认发 'change-me-in-env'，错映射后除 health 外全站 401。
 *
 * 测法：WEALTHPILOT_START_DRY_RUN=1 让脚本只做变量装配并输出 yes/no 判定后退出（不跑 mvn），
 * 判定不回显任何值；fixture .env 全部为假值，不涉及真实凭证。
 * 依赖 Git Bash（msys/cygwin，排除 WSL 路径语义差异）；不可用时按 assumption 跳过。
 */
class StartBackendScriptTest {
    private static Path script;
    private static String bash;

    @TempDir
    Path tmp;

    @BeforeAll
    static void locateScriptAndBash() {
        script = findRepoRoot().resolve("start-backend.sh");
        Assumptions.assumeTrue(Files.isRegularFile(script), "未找到仓库根 start-backend.sh");
        bash = findGitBash().orElse(null);
        Assumptions.assumeTrue(bash != null, "未找到 Git Bash（msys/cygwin），跳过启动脚本回归");
    }

    /**
     * 从 surefire 工作目录（模块目录）向上找到仓库根（含 start-backend.sh 的目录）。
     *
     * @return result
     */
    private static Path findRepoRoot() {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve("start-backend.sh"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("无法定位仓库根（start-backend.sh 所在目录）");
    }

    /**
     * 依次尝试 PATH 上的 bash 与 Git for Windows 常见安装位置，仅接受 msys/cygwin；找不到 → Optional.empty()。
     *
     * @return result
     */
    private static Optional<String> findGitBash() {
        List<String> candidates = new ArrayList<>();
        candidates.add("bash");
        String programFiles = System.getenv().getOrDefault("ProgramFiles", "C:\\Program Files");
        candidates.add(programFiles + "\\Git\\bin\\bash.exe");
        candidates.add(programFiles + "\\Git\\usr\\bin\\bash.exe");
        for (String candidate : candidates) {
            try {
                Process p = new ProcessBuilder(candidate, "-c", "echo $OSTYPE")
                        .redirectErrorStream(true).start();
                String out = readAll(p.getInputStream()).trim();
                if (p.waitFor(15, TimeUnit.SECONDS) && p.exitValue() == 0
                        && (out.startsWith("msys") || out.startsWith("cygwin"))) {
                    return Optional.of(candidate);
                }
            } catch (IOException | InterruptedException ignored) {
                // 换下一个候选
            }
        }
        return Optional.empty();
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        in.transferTo(buf);
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private record ScriptRun(int exitCode, String stdout, String stderr) {
    }

    /**
     * 写入 fixture .env 并以 dry-run 执行脚本。执行前从继承环境清掉相关变量，
     * 防止宿主 shell 已 export 的值泄漏进断言（externalApiToken 非 null 时除外）。
     *
     * @param envFileContent envFileContent
     * @param externalApiToken externalApiToken
     * @return result
     * @throws Exception when error
     */
    private ScriptRun runDryRun(String envFileContent, String externalApiToken) throws Exception {
        Path envFile = tmp.resolve("fixture.env");
        Files.writeString(envFile, envFileContent, StandardCharsets.UTF_8);

        ProcessBuilder pb = new ProcessBuilder(bash, script.toString().replace('\\', '/'));
        pb.environment().put("WEALTHPILOT_ENV_FILE", envFile.toString().replace('\\', '/'));
        pb.environment().put("WEALTHPILOT_START_DRY_RUN", "1");
        pb.environment().remove("WEALTHPILOT_LLM_TOKEN");
        pb.environment().remove("WEALTHPILOT_LLM_BASE_URL");
        if (externalApiToken == null) {
            pb.environment().remove("WEALTHPILOT_API_TOKEN");
        } else {
            pb.environment().put("WEALTHPILOT_API_TOKEN", externalApiToken);
        }

        Process p = pb.start();
        String stdout = readAll(p.getInputStream());
        String stderr = readAll(p.getErrorStream());
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "脚本 60s 内未退出");
        return new ScriptRun(p.exitValue(), stdout, stderr);
    }

    @Test
    void realWorldEnvWithoutApiTokenFallsBackToFrontendDefault() throws Exception {
        // 复刻真实 backend/.env 的变量集合：只有 LLM_TOKEN / WEALTH_API_TOKEN(CRM) / LLM_BASE_URL，
        // 无 WEALTHPILOT_API_TOKEN —— 修复前此处会把 CRM JWT 当成前端鉴权 token（全站 401 根因）。
        ScriptRun run = runDryRun("""
                WEALTHPILOT_LLM_TOKEN=fake-llm-token-for-test
                WEALTH_API_TOKEN=fake-crm-data-plane-jwt-for-test
                WEALTHPILOT_LLM_BASE_URL=__YOUR_BASE_URL__
                """, null);
        assertEquals(0, run.exitCode(), run.stderr());
        assertTrue(run.stdout().contains("DRYRUN api-token-equals-crm-token=no"), run.stdout());
        assertTrue(run.stdout().contains("DRYRUN api-token-is-default=yes"), run.stdout());
        assertTrue(run.stdout().contains("DRYRUN llm-token-from-env-file=yes"), run.stdout());
    }

    @Test
    void apiTokenFromEnvFileIsUsedAndNotConfusedWithCrmToken() throws Exception {
        ScriptRun run = runDryRun("""
                WEALTHPILOT_LLM_TOKEN=fake-llm-token-for-test
                WEALTHPILOT_API_TOKEN=fake-frontend-auth-token
                WEALTH_API_TOKEN=fake-crm-data-plane-jwt-for-test
                """, null);
        assertEquals(0, run.exitCode(), run.stderr());
        assertTrue(run.stdout().contains("DRYRUN api-token-equals-crm-token=no"), run.stdout());
        assertTrue(run.stdout().contains("DRYRUN api-token-is-default=no"), run.stdout());
    }

    @Test
    void externallySetApiTokenWinsOverEnvFile() throws Exception {
        // 外部 export 与 application.yml 占位符语义一致：优先于 .env。
        // 外部注入 change-me-in-env 时，即便 .env 有值也应落默认（is-default=yes 即证明外部值胜出）。
        ScriptRun run = runDryRun("""
                WEALTHPILOT_LLM_TOKEN=fake-llm-token-for-test
                WEALTHPILOT_API_TOKEN=fake-frontend-auth-token
                """, "change-me-in-env");
        assertEquals(0, run.exitCode(), run.stderr());
        assertTrue(run.stdout().contains("DRYRUN api-token-is-default=yes"), run.stdout());
    }

    @Test
    void missingLlmTokenFailsFastWithHint() throws Exception {
        // .env 只有 CRM 凭证时：LLM token 缺失必须快速失败，且提示不得再指向 WEALTH_API_TOKEN。
        ScriptRun run = runDryRun("""
                WEALTH_API_TOKEN=fake-crm-data-plane-jwt-for-test
                """, null);
        assertEquals(1, run.exitCode());
        assertTrue(run.stderr().contains("凭证不完整"), run.stderr());
        assertTrue(run.stderr().contains("WEALTHPILOT_LLM_TOKEN"), run.stderr());
    }
}
