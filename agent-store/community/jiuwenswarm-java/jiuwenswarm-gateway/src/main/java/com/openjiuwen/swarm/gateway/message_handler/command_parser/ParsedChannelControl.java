/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.message_handler.command_parser;

import java.util.Objects;

/**
 * Structured result of parsing a control-message text.
 *
 * <p>Mirrors Python's {@code ParsedChannelControl} ({@code @dataclass(frozen=True)}). Immutable (the Python dataclass
 * is frozen); Java mirrors this with final fields and no setters.
 *
 * @since 0.2.0
 */
public final class ParsedChannelControl {

    private final ParsedControlAction action;
    /** Mode subcommand value (only set when {@link #action} is {@code MODE_OK}). */
    private final String modeSubcommand;
    /** Switch subcommand value (only set when {@link #action} is {@code SWITCH_OK}). */
    private final String switchSubcommand;
    /** Branch name (only set when {@link #action} is {@code BRANCH_OK}). */
    private final String branchName;
    /** Rewind turn number (only set when {@link #action} is {@code REWIND_OK}). */
    private final Integer rewindTurn;
    /** Original pending rewind turn (for confirm/cancel). */
    private final Integer rewindPendingTurn;
    /** PR number/URL/free text for /review (nullable; empty = show PR list). */
    private final String prArg;
    /** Optional extra args for /security-review (nullable; empty = no args). */
    private final String securityReviewArg;
    /** Session reference for /join and /exit (nullable). Format: team_&lt;name&gt;_session_&lt;id&gt;. */
    private final String sessionRef;
    /** Member name for /join (nullable). */
    private final String memberName;

    /**
     * Full constructor.
     *
     * @param action action
     * @param modeSubcommand mode subcommand (nullable)
     * @param switchSubcommand switch subcommand (nullable)
     * @param branchName branch name (nullable)
     * @param rewindTurn rewind turn (nullable)
     * @param rewindPendingTurn rewind pending turn (nullable)
     * @since 0.2.0
     */
    public ParsedChannelControl(ParsedControlAction action, String modeSubcommand, String switchSubcommand,
            String branchName, Integer rewindTurn, Integer rewindPendingTurn) {
        this(action, modeSubcommand, switchSubcommand, branchName, rewindTurn, rewindPendingTurn,
                null, null, null, null);
    }

    /**
     * Extended constructor with review/security-review/join/exit fields.
     *
     * @since 0.2.5
     */
    public ParsedChannelControl(ParsedControlAction action, String modeSubcommand, String switchSubcommand,
            String branchName, Integer rewindTurn, Integer rewindPendingTurn,
            String prArg, String securityReviewArg, String sessionRef, String memberName) {
        this.action = Objects.requireNonNull(action, "action");
        this.modeSubcommand = modeSubcommand;
        this.switchSubcommand = switchSubcommand;
        this.branchName = branchName;
        this.rewindTurn = rewindTurn;
        this.rewindPendingTurn = rewindPendingTurn;
        this.prArg = prArg;
        this.securityReviewArg = securityReviewArg;
        this.sessionRef = sessionRef;
        this.memberName = memberName;
    }

    /** Convenience factory for a {@code NONE} action. */
    public static ParsedChannelControl none() {
        return new ParsedChannelControl(ParsedControlAction.NONE, null, null, null, null, null,
                null, null, null, null);
    }

    public ParsedControlAction getAction() {
        return action;
    }

    public String getModeSubcommand() {
        return modeSubcommand;
    }

    public String getSwitchSubcommand() {
        return switchSubcommand;
    }

    public String getBranchName() {
        return branchName;
    }

    public Integer getRewindTurn() {
        return rewindTurn;
    }

    public Integer getRewindPendingTurn() {
        return rewindPendingTurn;
    }

    public String getPrArg() {
        return prArg;
    }

    public String getSecurityReviewArg() {
        return securityReviewArg;
    }

    public String getSessionRef() {
        return sessionRef;
    }

    public String getMemberName() {
        return memberName;
    }

    @Override
    public String toString() {
        return "ParsedChannelControl{action=" + action + ", modeSubcommand=" + modeSubcommand
                + ", switchSubcommand=" + switchSubcommand + ", branchName=" + branchName
                + ", rewindTurn=" + rewindTurn + ", rewindPendingTurn=" + rewindPendingTurn
                + ", prArg=" + prArg + ", securityReviewArg=" + securityReviewArg
                + ", sessionRef=" + sessionRef + ", memberName=" + memberName + "}";
    }
}
