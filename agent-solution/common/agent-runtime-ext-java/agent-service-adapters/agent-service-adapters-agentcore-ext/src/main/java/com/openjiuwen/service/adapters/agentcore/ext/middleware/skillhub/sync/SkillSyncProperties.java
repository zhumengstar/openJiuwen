/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Public synchronization settings; connection and authentication belong to adapters.
 *
 * @since 2026-10-23
 */
@ConfigurationProperties(prefix = "openjiuwen.service.middleware.skillhub.sync")
public class SkillSyncProperties {
    private String encryptedAdminToken = "";
    private String versionRulesFile = "";
    private List<VersionRule> versionRules = new ArrayList<>();
    private boolean pollEnabled;
    private Duration pollInterval = Duration.ofMinutes(5);
    private double pollJitter = .2;
    private Duration pollInitialDelay = Duration.ofSeconds(30);
    private int metadataConcurrency = 2;
    private Duration publicationDrainTimeout = Duration.ofSeconds(60);
    private int maxRemovalsPerSync = 10;
    private SysopFallback sysopFallback = new SysopFallback();

    /**
     * Version selection mode of one pinned rule entry.
     *
     * @since 2026-10-23
     */
    public enum Mode {
        LATEST, PIN
    }

    /**
     * One external version rule: a skill identifier plus its selection mode and optional exact pin.
     *
     * @since 2026-10-23
     */
    public static class VersionRule {
        private String skillId;
        private String name;
        private Mode mode;
        private String version;

        /**
         * Returns the pinned skill identifier of one rule entry.
         *
         * @return skill identifier, never blank
         */
        public String getSkillId() {
            return skillId;
        }

        /**
         * Sets the pinned skill identifier of one rule entry.
         *
         * @param value skill identifier
         */
        public void setSkillId(String value) {
            skillId = value;
        }

        public String getName() {
            return name;
        }

        public void setName(String value) {
            name = value;
        }

        public Mode getMode() {
            return mode;
        }

        public void setMode(Mode value) {
            mode = value;
        }

        /**
         * Returns the pinned version of one rule entry.
         *
         * @return exact version, or null when the entry follows the latest publication
         */
        public String getVersion() {
            return version;
        }

        public void setVersion(String value) {
            version = value;
        }
    }

    /**
     * Settings for the local sysop fallback used when the host exposes no execution channel.
     *
     * @since 2026-10-23
     */
    public static class SysopFallback {
        private boolean enabled = true;
        private String workDir = "";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean value) {
            enabled = value;
        }

        public String getWorkDir() {
            return workDir;
        }

        public void setWorkDir(String value) {
            workDir = value;
        }
    }

    /**
     * Rejects contradictory settings before the service starts, so a misconfigured round cannot
     * half-publish.
     */
    public void validate() {
        boolean durationsUsable = isPositive(pollInterval) && isPositive(publicationDrainTimeout)
                && pollInitialDelay != null && !pollInitialDelay.isNegative();
        boolean limitsUsable = isUsableJitter(pollJitter) && metadataConcurrency > 0 && maxRemovalsPerSync >= 0;
        if (!durationsUsable || !limitsUsable) {
            throw new IllegalArgumentException("Invalid SkillHub synchronization settings");
        }
    }

    /**
     * Whether a configured duration is present and strictly positive.
     *
     * @param value duration to check, may be null
     * @return true when the value can be used as an interval or timeout
     */
    private static boolean isPositive(Duration value) {
        return value != null && !value.isNegative() && !value.isZero();
    }

    /**
     * Whether the poll jitter ratio stays inside the supported range.
     *
     * @param jitter configured jitter ratio
     * @return true when the ratio is finite and within [0, 1)
     */
    private static boolean isUsableJitter(double jitter) {
        return Double.isFinite(jitter) && jitter >= 0 && jitter < 1;
    }

    public String getEncryptedAdminToken() {
        return encryptedAdminToken;
    }

    public void setEncryptedAdminToken(String v) {
        encryptedAdminToken = v;
    }

    public String getVersionRulesFile() {
        return versionRulesFile;
    }

    public void setVersionRulesFile(String v) {
        versionRulesFile = v;
    }

    public List<VersionRule> getVersionRules() {
        return versionRules;
    }

    public void setVersionRules(List<VersionRule> v) {
        versionRules = v;
    }

    public boolean isPollEnabled() {
        return pollEnabled;
    }

    public void setPollEnabled(boolean v) {
        pollEnabled = v;
    }

    public Duration getPollInterval() {
        return pollInterval;
    }

    public void setPollInterval(Duration v) {
        pollInterval = v;
    }

    public double getPollJitter() {
        return pollJitter;
    }

    public void setPollJitter(double v) {
        pollJitter = v;
    }

    public Duration getPollInitialDelay() {
        return pollInitialDelay;
    }

    public void setPollInitialDelay(Duration v) {
        pollInitialDelay = v;
    }

    public int getMetadataConcurrency() {
        return metadataConcurrency;
    }

    public void setMetadataConcurrency(int v) {
        metadataConcurrency = v;
    }

    public Duration getPublicationDrainTimeout() {
        return publicationDrainTimeout;
    }

    public void setPublicationDrainTimeout(Duration v) {
        publicationDrainTimeout = v;
    }

    public int getMaxRemovalsPerSync() {
        return maxRemovalsPerSync;
    }

    public void setMaxRemovalsPerSync(int v) {
        maxRemovalsPerSync = v;
    }

    public SysopFallback getSysopFallback() {
        return sysopFallback;
    }

    public void setSysopFallback(SysopFallback v) {
        sysopFallback = v;
    }
}
