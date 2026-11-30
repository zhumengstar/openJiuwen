/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.cron;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Persistent JSON store for {@link CronJob} instances.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.cron.store.CronJobStore}. Python uses {@code asyncio.Lock} for
 * serialized file access; Java uses a {@link ReentrantLock} and surfaces async-returning methods as
 * {@link CompletableFuture} on virtual threads. Atomic writes go through a {@code .tmp} sibling + move (mirrors the
 * Python {@code tmp.replace(path)} pattern).
 *
 * @since 0.2.0
 */
public class CronJobStore {

    private static final Logger LOG = LoggerFactory.getLogger(CronJobStore.class);

    /** proactive.tick mode identifier — auto-registered by proactive_cron_sync, config-driven. */
    private static final String PROACTIVE_TICK_MODE = "proactive.tick";

    /** Only these patch keys are accepted on proactive.tick jobs (schedule + internal fields). */
    private static final java.util.Set<String> PROACTIVE_UPDATE_ALLOWED_KEYS = java.util.Set.of(
            "cron_expr", "timezone", "expired", "updated_at");

    private final Path path;
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * Thrown when a proactive.tick job is manually deleted/toggled/patched with non-schedule fields.
     *
     * <p>All delete paths (web handler / TUI / cron / NL cron tool) share the store layer; this
     * exception lets callers intercept uniformly, avoiding config-switch / cron-store inconsistency.
     */
    public static class ProactiveJobProtectedException extends RuntimeException {
        public ProactiveJobProtectedException(String message) {
            super(message);
        }
    }

    /**
     * @param path cron-jobs.json path (nullable → {@link Paths#getCronJobsPath()})
     * @since 0.2.0
     */
    public CronJobStore(Path path) {
        this.path = path != null ? path : Paths.getCronJobsPath();
    }

    /** No-arg constructor — uses the default cron-jobs path. */
    public CronJobStore() {
        this(null);
    }

    /** @return the store path. */
    public Path getPath() {
        return path;
    }

    /**
     * List all jobs, sorted by {@code (updated_at, created_at)} descending.
     *
     * @return a future that completes with the job list
     * @since 0.2.0
     */
    public CompletableFuture<List<CronJob>> listJobs() {
        return CompletableFuture.supplyAsync(() -> {
            lock.lock();
            try {
                Map<String, Object> data = readJsonUnlocked();
                Object jobs = data.get("jobs");
                List<CronJob> out = new ArrayList<>();
                if (jobs instanceof List<?> list) {
                    for (Object item : list) {
                        try {
                            if (item instanceof Map<?, ?> m) {
                                @SuppressWarnings("unchecked")
                                Map<String, Object> typed = (Map<String, Object>) m;
                                out.add(CronJob.fromDict(typed));
                            }
                        } catch (Exception e) {
                            LOG.warn("failed to parse cron job entry: {}", e.getMessage());
                        }
                    }
                }
                out.sort(Comparator.comparingDouble((CronJob j) -> {
                    double u = j.getUpdatedAt() != null ? j.getUpdatedAt() : 0.0;
                    double c = j.getCreatedAt() != null ? j.getCreatedAt() : 0.0;
                    return u + c;
                }).reversed());
                return out;
            } finally {
                lock.unlock();
            }
        });
    }

    /**
     * Get a single job by id.
     *
     * @param jobId job id
     * @return a future that completes with the job, or {@code null} if not found
     * @since 0.2.0
     */
    public CompletableFuture<CronJob> getJob(String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return CompletableFuture.completedFuture(null);
        }
        return listJobs().thenApply(jobs -> jobs.stream()
                .filter(j -> jobId.equals(j.getId()))
                .findFirst()
                .orElse(null));
    }

    /**
     * Create a new job.
     *
     * @param params job parameters (all keyword-only in Python)
     * @return a future that completes with the created job
     * @since 0.2.0
     */
    public CompletableFuture<CronJob> createJob(CreateJobParams params) {
        return CompletableFuture.supplyAsync(() -> {
            double now = System.currentTimeMillis() / 1000.0;
            String jobId = params.jobId != null && !params.jobId.isBlank() ? params.jobId : UUID.randomUUID().toString()
                    .replace("-", "");
            CronJob job = new CronJob(jobId, params.name, params.cronExpr, params.timezone, params.targets);
            job.setEnabled(params.enabled);
            job.setDescription(params.description != null ? params.description : "");
            job.setWakeOffsetSeconds(params.wakeOffsetSeconds != null ? params.wakeOffsetSeconds : 300);
            job.setSessionId(params.sessionId);
            job.setChatType(params.chatType);
            job.setMode(params.mode != null ? params.mode : "agent");
            job.setDeleteAfterRun(params.deleteAfterRun != null && params.deleteAfterRun);
            job.setCreatedAt(now);
            job.setUpdatedAt(now);
            // Validate round-trip
            CronJob validated = CronJob.fromDict(job.toDict());
            upsertJob(validated);
            return validated;
        });
    }

    /**
     * Update a job by id with a patch map.
     *
     * @param jobId job id
     * @param patch patch map (may contain any subset of fields)
     * @return a future that completes with the updated job
     * @since 0.2.0
     */
    public CompletableFuture<CronJob> updateJob(String jobId, Map<String, Object> patch) {
        final Map<String, Object> fPatch = patch != null ? new LinkedHashMap<>(patch) : new LinkedHashMap<>();
        return CompletableFuture.supplyAsync(() -> {
            if (jobId == null || jobId.isBlank()) {
                throw new IllegalArgumentException("id is required");
            }
            try {
                return getJob(jobId).join();
            } catch (Exception e) {
                throw new IllegalArgumentException("job not found: " + jobId);
            }
        }).thenApply(existing -> {
            if (existing == null) {
                throw new IllegalArgumentException("job not found: " + jobId);
            }
            // proactive.tick job: only schedule fields (cron_expr/timezone) allowed;
            // name/enabled/description/wake_offset/targets/mode etc. are config-driven.
            String existingMode = existing.getMode() != null ? existing.getMode().strip().toLowerCase() : "";
            if (PROACTIVE_TICK_MODE.equals(existingMode)) {
                var dropped = fPatch.keySet().stream()
                        .filter(k -> !PROACTIVE_UPDATE_ALLOWED_KEYS.contains(k))
                        .toList();
                if (!dropped.isEmpty()) {
                    LOG.warn("[CronStore] reject proactive.tick update fields on job={}: {} (only {} allowed)",
                            jobId, String.join(", ", dropped),
                            String.join(", ", PROACTIVE_UPDATE_ALLOWED_KEYS.stream().sorted().toList()));
                    fPatch.keySet().retainAll(PROACTIVE_UPDATE_ALLOWED_KEYS);
                }
            }
            // Apply patch
            if (fPatch.containsKey("name")) {
                existing.setName(String.valueOf(fPatch.get("name")));
            }
            if (fPatch.containsKey("enabled")) {
                boolean newEnabled = Boolean.TRUE.equals(fPatch.get("enabled"));
                existing.setEnabled(newEnabled);
                if (newEnabled && !fPatch.containsKey("expired")) {
                    existing.setExpired(false);
                }
            }
            if (fPatch.containsKey("cron_expr")) {
                existing.setCronExpr(String.valueOf(fPatch.get("cron_expr")));
                if (!fPatch.containsKey("expired")) {
                    existing.setExpired(false);
                }
            }
            if (fPatch.containsKey("timezone")) {
                existing.setTimezone(String.valueOf(fPatch.get("timezone")));
            }
            if (fPatch.containsKey("wake_offset_seconds")) {
                Object wos = fPatch.get("wake_offset_seconds");
                try {
                    int w;
                    if (wos instanceof Number n) {
                        w = n.intValue();
                    } else {
                        w = Integer.parseInt(String.valueOf(wos));
                    }
                    existing.setWakeOffsetSeconds(Math.max(0, w));
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("wake_offset_seconds must be int");
                }
            }
            if (fPatch.containsKey("description")) {
                existing.setDescription(String.valueOf(fPatch.get("description")));
            }
            if (fPatch.containsKey("targets")) {
                existing.setTargets(String.valueOf(fPatch.get("targets")));
            }
            if (fPatch.containsKey("session_id")) {
                existing.setSessionId(strOrNull(fPatch.get("session_id")));
            }
            if (fPatch.containsKey("chat_type")) {
                existing.setChatType(strOrNull(fPatch.get("chat_type")));
            }
            if (fPatch.containsKey("expired")) {
                existing.setExpired(Boolean.TRUE.equals(fPatch.get("expired")));
            }
            if (fPatch.containsKey("mode")) {
                existing.setMode(CronJob.normalizeCronJobMode(fPatch.get("mode"), CronJob.CRON_JOB_DEFAULT_MODE));
            }
            if (fPatch.containsKey("delete_after_run")) {
                existing.setDeleteAfterRun(Boolean.TRUE.equals(fPatch.get("delete_after_run")));
            }
            if (fPatch.containsKey("timeout_seconds")) {
                Object rawTimeout = fPatch.get("timeout_seconds");
                if (rawTimeout == null) {
                    existing.setTimeoutSeconds(null);
                } else {
                    existing.setTimeoutSeconds(CronJob.normalizeCronJobTimeoutSeconds(rawTimeout));
                }
            }
            if (fPatch.containsKey("project_id")) {
                Object rawPid = fPatch.get("project_id");
                String newPid = rawPid instanceof String s && !s.strip().isEmpty() ? s.strip() : "";
                existing.setProjectId(newPid);
            }
            if (fPatch.containsKey("last_session_id")) {
                existing.setLastSessionId(strOrNull(fPatch.get("last_session_id")));
            }
            if (fPatch.containsKey("model_name")) {
                existing.setModelName(strOrNull(fPatch.get("model_name")));
            }
            if (fPatch.containsKey("work_mode")) {
                existing.setWorkMode(
                        com.openjiuwen.swarm.common.WorkMode.normalizeWorkMode(
                                fPatch.get("work_mode"),
                                com.openjiuwen.swarm.common.WorkMode.DEFAULT_WEB_WORK_MODE));
            }
            existing.setUpdatedAt(System.currentTimeMillis() / 1000.0);
            // Validate round-trip
            CronJob validated = CronJob.fromDict(existing.toDict());
            upsertJob(validated);
            return validated;
        });
    }

    /**
     * Delete a job by id.
     *
     * @param jobId job id
     * @return a future that completes with {@code true} if deleted, {@code false} if not found
     * @since 0.2.0
     */
    public CompletableFuture<Boolean> deleteJob(String jobId) {
        return deleteJob(jobId, false);
    }

    /**
     * Delete a job by id.
     *
     * <p>proactive.tick jobs are protected from manual deletion unless {@code force=true} — only
     * {@code proactive_cron_sync} may delete them (on config-switch off).
     *
     * @param jobId job id
     * @param force bypass proactive.tick protection (internal use only)
     * @return a future that completes with {@code true} if deleted, {@code false} if not found
     * @since 0.2.5
     */
    public CompletableFuture<Boolean> deleteJob(String jobId, boolean force) {
        // Proactive protection check (outside file lock to avoid blocking on get_job)
        if (!force) {
            CronJob existing;
            try {
                existing = getJob(jobId).join();
            } catch (Exception e) {
                existing = null;
            }
            if (existing != null) {
                String mode = existing.getMode() != null ? existing.getMode().strip().toLowerCase() : "";
                if (PROACTIVE_TICK_MODE.equals(mode)) {
                    throw new ProactiveJobProtectedException(
                            "主动推荐定时任务由设置→主动推荐开关控制，不能删除；请到设置关闭开关。");
                }
            }
        }
        return CompletableFuture.supplyAsync(() -> {
            lock.lock();
            try {
                Map<String, Object> data = readJsonUnlocked();
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> jobs = (List<Map<String, Object>>) data.getOrDefault("jobs",
                        new ArrayList<>());
                boolean deleted = jobs.removeIf(j -> jobId.equals(j.get("id")));
                if (deleted) {
                    data.put("version", ((Number) data.getOrDefault("version", 1)).intValue());
                    writeJsonUnlocked(data);
                }
                return deleted;
            } finally {
                lock.unlock();
            }
        });
    }

    /**
     * Upsert a job into the store.
     *
     * @since 0.2.0
     */
    void upsertJob(CronJob job) {
        lock.lock();
        try {
            Map<String, Object> data = readJsonUnlocked();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> jobs = (List<Map<String, Object>>) data.getOrDefault("jobs",
                    new ArrayList<>());
            jobs.removeIf(j -> job.getId().equals(j.get("id")));
            jobs.add(job.toDict());
            data.put("version", ((Number) data.getOrDefault("version", 1)).intValue());
            data.put("jobs", jobs);
            writeJsonUnlocked(data);
        } finally {
            lock.unlock();
        }
    }

    private Map<String, Object> readJsonUnlocked() {
        if (!Files.exists(path)) {
            Map<String, Object> def = new LinkedHashMap<>();
            def.put("version", 1);
            def.put("jobs", new ArrayList<>());
            return def;
        }
        try {
            String content = Files.readString(path);
            @SuppressWarnings("unchecked")
            Map<String, Object> data = Json.MAPPER.readValue(content, Map.class);
            data.putIfAbsent("version", 1);
            data.putIfAbsent("jobs", new ArrayList<>());
            return data;
        } catch (Exception e) {
            LOG.warn("failed to read cron jobs file {}: {}", path, e.getMessage());
            Map<String, Object> def = new LinkedHashMap<>();
            def.put("version", 1);
            def.put("jobs", new ArrayList<>());
            return def;
        }
    }

    private void writeJsonUnlocked(Map<String, Object> data) {
        try {
            Files.createDirectories(path.getParent());
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            String json = Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(data);
            Files.writeString(tmp, json);
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new CompletionException("failed to write cron jobs file " + path, e);
        }
    }

    /**
     * Create-job parameters (mirrors Python's keyword-only {@code create_job} signature).
     *
     * @since 0.2.0
     */
    public static final class CreateJobParams {
        private final String jobId;
        private final String name;
        private final String cronExpr;
        private final String timezone;
        private final String description;
        private final String targets;
        private final boolean enabled;
        private final Integer wakeOffsetSeconds;
        private final String sessionId;
        private final String chatType;
        private final String mode;
        private final Boolean deleteAfterRun;

        private CreateJobParams(Builder b) {
            this.jobId = b.jobId;
            this.name = b.name;
            this.cronExpr = b.cronExpr;
            this.timezone = b.timezone;
            this.description = b.description;
            this.targets = b.targets;
            this.enabled = b.enabled;
            this.wakeOffsetSeconds = b.wakeOffsetSeconds;
            this.sessionId = b.sessionId;
            this.chatType = b.chatType;
            this.mode = b.mode;
            this.deleteAfterRun = b.deleteAfterRun;
        }

        public static Builder builder() {
            return new Builder();
        }

        public static final class Builder {
            private String jobId;
            private String name;
            private String cronExpr;
            private String timezone;
            private String description = "";
            private String targets;
            private boolean enabled = true;
            private Integer wakeOffsetSeconds;
            private String sessionId;
            private String chatType;
            private String mode = "agent";
            private Boolean deleteAfterRun;

            public Builder jobId(String v) { this.jobId = v; return this; }
            public Builder name(String v) { this.name = v; return this; }
            public Builder cronExpr(String v) { this.cronExpr = v; return this; }
            public Builder timezone(String v) { this.timezone = v; return this; }
            public Builder description(String v) { this.description = v; return this; }
            public Builder targets(String v) { this.targets = v; return this; }
            public Builder enabled(boolean v) { this.enabled = v; return this; }
            public Builder wakeOffsetSeconds(Integer v) { this.wakeOffsetSeconds = v; return this; }
            public Builder sessionId(String v) { this.sessionId = v; return this; }
            public Builder chatType(String v) { this.chatType = v; return this; }
            public Builder mode(String v) { this.mode = v; return this; }
            public Builder deleteAfterRun(Boolean v) { this.deleteAfterRun = v; return this; }

            public CreateJobParams build() {
                return new CreateJobParams(this);
            }
        }
    }

    private static String strOrNull(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v);
        return s.isEmpty() ? null : s;
    }
}
