/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.Updater.WindowsUpdaterService;

/**
 * Unit tests for {@link Updater} version comparison, mirroring the Python
 * {@code _is_newer_version} behavior. Network-dependent code paths are not
 * exercised here; SHA256 verification is covered indirectly through the
 * download worker which requires an HTTP fixture (out of scope for unit
 * tests).
 *
 * @since 0.2.0
 */
class UpdaterTest {

    @Test
    void isNewerVersion_trueForHigherPatch() {
        assertTrue(Updater.isNewerVersion("0.2.1", "0.2.0"));
    }

    @Test
    void isNewerVersion_trueForHigherMinor() {
        assertTrue(Updater.isNewerVersion("0.3.0", "0.2.9"));
    }

    @Test
    void isNewerVersion_trueForHigherMajor() {
        assertTrue(Updater.isNewerVersion("1.0.0", "0.9.9"));
    }

    @Test
    void isNewerVersion_falseForEqual() {
        assertFalse(Updater.isNewerVersion("0.2.0", "0.2.0"));
    }

    @Test
    void isNewerVersion_falseForLower() {
        assertFalse(Updater.isNewerVersion("0.1.9", "0.2.0"));
    }

    @Test
    void isNewerVersion_handlesVPrefix() {
        assertTrue(Updater.isNewerVersion("v0.2.1", "0.2.0"));
        assertTrue(Updater.isNewerVersion("0.2.1", "v0.2.0"));
    }

    @Test
    void isNewerVersion_stripsAllLeadingVPrefixes() {
        // Python lstrip("vV") strips ALL leading v/V chars (e.g. "vv1.2.3" -> "1.2.3").
        // Regression for the single-char strip bug.
        assertTrue(Updater.isNewerVersion("vv0.2.1", "0.2.0"));
        assertTrue(Updater.isNewerVersion("VV0.2.1", "0.2.0"));
        assertTrue(Updater.isNewerVersion("vV0.2.1", "0.2.0"));
        // Equal after stripping all v/V
        assertFalse(Updater.isNewerVersion("vv0.2.0", "0.2.0"));
    }

    @Test
    void isNewerVersion_handlesDifferentSegmentCounts() {
        // 1.2 and 1.2.0.0 are numerically equal when zero-padded
        assertFalse(Updater.isNewerVersion("1.2", "1.2.0.0"));
        assertFalse(Updater.isNewerVersion("1.2.0.0", "1.2"));
        // 1.2.0.0 is NOT newer than 1.2.1 (third segment 0 < 1)
        assertFalse(Updater.isNewerVersion("1.2.0.0", "1.2.1"));
        assertTrue(Updater.isNewerVersion("1.2.1", "1.2.0.0"));
    }

    @Test
    void isNewerVersion_fallsBackToZeroForNonNumeric() {
        assertFalse(Updater.isNewerVersion("abc", "0.0.1"));
        assertTrue(Updater.isNewerVersion("0.0.2", "abc"));
    }

    @Test
    void windowsUpdaterService_initialStatusIsIdle() {
        WindowsUpdaterService svc = new WindowsUpdaterService();
        java.util.Map<String, Object> status = svc.getStatus();
        // Platform-agnostic assertion: idle state regardless of OS
        assertFalse((boolean) status.get("has_update"));
    }
}
