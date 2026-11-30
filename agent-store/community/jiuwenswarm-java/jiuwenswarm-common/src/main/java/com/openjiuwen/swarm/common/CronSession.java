package com.openjiuwen.swarm.common;

/**
 * Cron execution session identity helpers.
 *
 * <p>Mirrors {@code jiuwenswarm/common/cron_session.py}.
 */
public final class CronSession {

    private CronSession() {
    }

    /**
     * Return {@code true} for scheduled-job execution sessions ({@code cron_*}).
     *
     * <p>Cron runs have no operator on the other end, so interactive permission
     * interrupts cannot be answered and must not be attached.
     *
     * @param sessionId the session id, may be {@code null}
     * @return {@code true} when the session id starts with {@code "cron"}
     */
    public static boolean isCronExecutionSession(String sessionId) {
        if (sessionId == null) {
            return false;
        }
        return sessionId.strip().startsWith("cron");
    }
}
