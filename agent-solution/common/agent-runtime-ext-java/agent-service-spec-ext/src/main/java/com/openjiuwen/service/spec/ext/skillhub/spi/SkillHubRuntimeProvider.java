/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.ext.skillhub.spi;

import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubSearchResult;

import java.nio.file.Path;
import java.util.List;

/**
 * SkillHub runtime-access Provider: extends the startup-time {@link SkillHubProvider}
 * method surface with runtime query/download methods.
 *
 * <p>Carried as a sub-interface so the existing startup contract stays untouched:
 * providers that only implement {@link SkillHubProvider} and the whole
 * {@code SkillHubManager} startup batch-download chain behave exactly as before.
 *
 * <p>Lifecycle: the runtime-access component ({@code SkillHubRuntimeAccess}) calls
 * {@link #start} once with deployment-stable config and an already-decrypted token
 * before invoking {@link #search} / {@link #download(String)}; the provider must
 * retain that config (especially {@code localDir}) for runtime downloads.
 * No batch download is triggered by this lifecycle — {@link #download} here fetches
 * exactly one skill by id.
 *
 * <p>Thread discipline: search/download/verify may run on background threads;
 * registration into agent-core's {@code SkillManager} (not thread-safe) is the
 * caller's responsibility and must happen on the request thread.
 *
 * @since 2026-09-16
 */
public interface SkillHubRuntimeProvider extends SkillHubProvider {
    /**
     * Search skills on the hub by keyword.
     *
     * @param keyword search keyword (matched against skill name/description);
     *                blank keyword means "list all"
     * @return matching skill candidates (empty list when nothing matches, never null)
     */
    List<SkillHubSearchResult> search(String keyword);

    /**
     * Download exactly one skill by id into the configured {@code localDir}.
     *
     * <p>This method only downloads; integrity verification is handled by
     * {@link #verify(Path)} (called by the runtime-access component).
     *
     * @param skillId the skill asset id on the hub
     * @return the local path of the extracted skill directory (pending verification)
     */
    Path download(String skillId);
}
