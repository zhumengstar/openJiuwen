/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillInvocationGuard;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.ExternalListFileLoader;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.LocalSkillRecord;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.PublishedSkillSnapshot;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillManifestStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPathSafety;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPublicationCoordinator;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncProperties;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubErrorCategory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubSearchResult;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubProvider;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * FEAT-054/072 运行期技能取源门面。
 *
 * <p>两种模式，由 {@code skillhub.enabled} 决定，互不共用缓存：</p>
 * <ul>
 *   <li><b>PUBLISHED</b>：同步开启时只读已发布且满足当前可见范围与 pin 规则的合规缓存，
 *       不旁路下载、不写 active。取源返回 {@link SourceLease}，覆盖业务复制与注册期间的
 *       最后一次源读取，因此发布者不会在读取途中替换内容。</li>
 *   <li><b>INDEPENDENT</b>：同步关闭时保持 FEAT-072 之前的按需语义不变——{@code download(skillId)}
 *       直接委托自有 provider 并校验结果，不做发布缓存、不分段加锁、不引入 staging 与原子替换，
 *       也不改写 {@code localDir}。只认三参构造器的既有业务调用方（如 DA 的
 *       {@code DaSkillHubAccess}）因此看不到行为差异。</li>
 * </ul>
 *
 * <p>不支持的适配器 type 明确失败，不静默回退到 openjiuwen。凭据、候选句柄与预签名地址
 * 不进入日志与异常文本。</p>
 *
 * @since 2026-09-16
 */
public class SkillHubRuntimeAccess implements SkillHubRuntimeProvider, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(SkillHubRuntimeAccess.class);
    private static final Duration WAIT = Duration.ofSeconds(60L);

    private final SkillHubRuntimeProvider provider;
    private final SkillHubConfig config;
    private final String decryptedToken;
    private final SkillHubMiddlewareProperties hub;
    private final SkillSyncProperties sync;
    private final SkillManifestStore store;
    private final SkillPublicationCoordinator coordinator;
    private final ExternalListFileLoader loader;
    private final String unsupportedType;
    private final SkillPathSafety paths = new SkillPathSafety();
    private boolean started;
    private boolean closing;
    private int activeSources;

    /**
     * Construct the independent on-demand component (not yet started).
     *
     * <p>Behaviour is exactly the pre-FEAT-072 contract: {@code download(skillId)} delegates to the
     * provider and verifies the result, with no publication cache, no segment lock and no staging
     * directory. Business callers that only know this three-argument form therefore see no change.
     *
     * @param provider the provider; must implement {@link SkillHubRuntimeProvider}
     * @param config SkillHub connection config (endpoint, localDir, etc.)
     * @param decryptedToken already-decrypted plaintext token (empty = anonymous)
     */
    public SkillHubRuntimeAccess(SkillHubProvider provider, SkillHubConfig config, String decryptedToken) {
        if (!(provider instanceof SkillHubRuntimeProvider runtimeProvider)) {
            throw new IllegalStateException(
                    "SkillHub runtime-access requires a SkillHubRuntimeProvider, got " + provider.getClass().getName());
        }
        this.provider = runtimeProvider;
        this.config = Objects.requireNonNull(config, "config");
        this.decryptedToken = decryptedToken == null ? "" : decryptedToken;
        this.hub = null;
        this.sync = null;
        this.store = null;
        this.coordinator = null;
        this.loader = null;
        this.unsupportedType = null;
    }

    public SkillHubRuntimeAccess(
            SkillHubMiddlewareProperties hub, SkillSyncProperties sync, SkillManifestStore store,
            SkillPublicationCoordinator coordinator, ExternalListFileLoader loader) {
        this.hub = Objects.requireNonNull(hub, "hub");
        this.sync = Objects.requireNonNull(sync, "sync");
        this.store = Objects.requireNonNull(store, "store");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.loader = Objects.requireNonNull(loader, "loader");
        this.provider = null;
        this.config = null;
        this.decryptedToken = "";
        this.unsupportedType = null;
    }

    private SkillHubRuntimeAccess(String type) {
        this.unsupportedType = type;
        this.provider = null;
        this.config = null;
        this.decryptedToken = "";
        this.hub = null;
        this.sync = null;
        this.store = null;
        this.coordinator = null;
        this.loader = null;
    }

    /**
     * Builds an access object that fails every call, so an unsupported adapter type never silently
     * falls back to openJiuwen.
     *
     * @param type configured adapter type
     * @return access object that rejects every operation
     */
    public static SkillHubRuntimeAccess unsupported(String type) {
        return new SkillHubRuntimeAccess(Objects.requireNonNull(type, "type"));
    }

    /**
     * Starts the underlying provider once; repeated calls are ignored.
     */
    public synchronized void start() {
        if (!this.started) {
            if (this.closing) {
                throw new IllegalStateException("SkillHub runtime-access is closing");
            }
            if (this.provider != null) {
                this.provider.start(this.config, this.decryptedToken);
            }
            this.started = true;
        }
    }

    /**
     * Legacy provider entry point; connection settings come from the constructor, so both arguments
     * are ignored.
     *
     * @param ignored unused legacy connection config
     * @param ignoredToken unused legacy token
     */
    public void start(SkillHubConfig ignored, String ignoredToken) {
        this.start();
    }

    /**
     * Always fails: batch synchronization belongs to the sync lifecycle, not to runtime access.
     *
     * @param ignored unused legacy connection config
     * @param ignoredToken unused legacy token
     * @return never returned; the call always throws
     */
    public boolean download(SkillHubConfig ignored, String ignoredToken) {
        throw failure(SkillHubErrorCategory.UNSUPPORTED, "runtime access does not perform batch synchronization");
    }

    /**
     * Searches the hub while holding a source lease, so the listing cannot change mid-call.
     *
     * @param keyword hub search keyword
     * @return matching hub entries
     */
    public List<SkillHubSearchResult> search(String keyword) {
        this.beginSource();

        List<SkillHubSearchResult> results;
        try {
            this.requireSupported();
            if (this.store != null) {
                ExternalListFileLoader.Rules publishedRules = this.currentRules();
                String needle = keyword == null ? "" : keyword.toLowerCase(Locale.ROOT);
                return this.store.snapshot().records().stream().filter(record -> isPermitted(record, publishedRules))
                        .filter(
                        record -> needle.isBlank() || record.skillId().toLowerCase(Locale.ROOT).contains(needle)
                        || record.displayName().toLowerCase(Locale.ROOT).contains(needle)
                                || record.description().toLowerCase(Locale.ROOT).contains(needle))
                        .map(
                        record -> new SkillHubSearchResult(
                        record.skillId(), record.displayName(), record.resolvedVersion(), record.description()))
                        .toList();
            }

            results = this.provider.search(keyword);
        } finally {
            this.finishSource();
        }

        return results;
    }

    /**
     * Resolves one skill for on-demand use: published mode reads the compliant cache, independent
     * mode delegates to the provider.
     *
     * @param skillId hub skill identifier
     * @return local directory holding the skill content
     */
    public Path download(String skillId) {
        Path resolved;
        try (SourceLease source = this.source(skillId, null)) {
            resolved = source.path();
        }

        return resolved;
    }

    /**
     * Returns a lease that keeps the resolved skill readable until the caller closes it, covering
     * business copies and agent registration.
     *
     * @param skillId hub skill identifier
     * @param inherited invocation usage whose directory lease should be reused, or null
     * @return lease whose {@code path()} stays valid until closed
     */
    public SourceLease source(String skillId, SkillInvocationGuard.InvocationUsage inherited) {
        if (skillId != null && !skillId.isBlank()) {
            this.beginSource();
            AutoCloseable protection = null;
            boolean transferred = false;

            SourceLease lease;
            try {
                this.requireSupported();
                Path source;
                if (this.store != null) {
                    protection = this.acquireDirectory(inherited);
                    PublishedSkillSnapshot snapshot = this.store.snapshot();
                    LocalSkillRecord record = snapshot.records().stream().filter(item -> item.skillId().equals(skillId))
                            .findFirst()
                            .orElseThrow(() -> failure(SkillHubErrorCategory.NOT_FOUND, "skill is not published"));
                    if (!isPermitted(record, this.currentRules())) {
                        throw failure(
                                SkillHubErrorCategory.ACCESS_DENIED,
                                "published skill does not satisfy current visibility or pin");
                    }

                    source = this.paths.resolveRelative(snapshot.activeRoot(), record.relativePath());
                    this.verifyPublished(source, record);
                } else {
                    source = this.provider.download(skillId);
                    if (!this.provider.verify(source)) {
                        throw failure(
                                SkillHubErrorCategory.CHECKSUM_MISMATCH, "runtime download verify failed skillId="
                                + skillId);
                    }
                }

                SourceLease result = new SourceLease(source, protection);
                transferred = true;
                lease = result;
            } catch (IOException ex) {
                throw failure(SkillHubErrorCategory.DOWNLOAD_FAILED, "runtime source is unavailable");
            } finally {
                if (!transferred) {
                    try {
                        closeProtection(protection);
                    } finally {
                        this.finishSource();
                    }
                }
            }

            return lease;
        } else {
            throw failure(SkillHubErrorCategory.NOT_FOUND, "invalid skill ID");
        }
    }

    /**
     * Verifies that a local skill directory still carries readable skill metadata.
     *
     * @param skillPath skill directory to check
     * @return true when the directory holds valid skill content
     */
    public boolean verify(Path skillPath) {
        this.beginSource();

        try {
            this.requireSupported();
            if (this.store == null) {
                return this.provider.verify(skillPath);
            } else {
                AutoCloseable acquired = this.acquireDirectory(null);
                try (QuietCloseable usage = new QuietCloseable(acquired)) {
                    PublishedSkillSnapshot snapshot = this.store.snapshot();
                    ExternalListFileLoader.Rules rules = this.currentRules();

                    for (LocalSkillRecord record : snapshot.records()) {
                        Path published = this.paths.resolveRelative(snapshot.activeRoot(), record.relativePath());
                        if (published.equals(skillPath.toAbsolutePath().normalize()) && isPermitted(record, rules)) {
                            this.verifyPublished(published, record);
                            return true;
                        }
                    }

                    return false;
                } catch (IOException | RuntimeException ex) {
                    return false;
                }
            }
        } finally {
            this.finishSource();
        }
    }

    public synchronized boolean isStarted() {
        return this.started;
    }

    @Override
    public synchronized void close() {
        if (this.started) {
            this.started = false;
            this.closing = true;
            if (this.activeSources == 0) {
                this.stopResources();
            }
        }
    }

    /**
     * Stops the access object and every resource it started; equivalent to {@link #close()}.
     */
    public void stop() {
        this.close();
    }

    private synchronized void beginSource() {
        if (!this.started) {
            throw new IllegalStateException("SkillHub runtime-access not started");
        } else {
            this.activeSources++;
        }
    }

    private synchronized void finishSource() {
        this.activeSources--;
        if (this.closing && this.activeSources == 0) {
            this.stopResources();
        }
    }

    private void stopResources() {
        if (this.provider != null) {
            this.provider.stop();
        }
        this.closing = false;
    }

    private AutoCloseable acquireDirectory(SkillInvocationGuard.InvocationUsage inherited) {
        if (inherited != null) {
            return inherited.retain();
        } else {
            try {
                return this.coordinator.acquireUsage(WAIT);
            } catch (InterruptedException ex) {
                // G.CON.10: no interrupt-bit restore here; the rethrown exception carries the cause.
                throw failure(SkillHubErrorCategory.DOWNLOAD_FAILED, "published cache acquisition interrupted");
            } catch (TimeoutException ex) {
                throw failure(SkillHubErrorCategory.DOWNLOAD_FAILED, "published cache is not ready");
            }
        }
    }

    private ExternalListFileLoader.Rules currentRules() {
        try {
            return this.loader.load(this.hub, this.sync);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            throw failure(SkillHubErrorCategory.ACCESS_DENIED, "current skill rules are unavailable");
        }
    }

    /**
     * Adapts a close handle whose failure is already absorbed by the close helper.
     *
     * @param delegate close handle supplied by the publication coordinator
     */
    private record QuietCloseable(AutoCloseable delegate) implements AutoCloseable {
        @Override
        public void close() {
            SkillHubCloseables.closeQuietly(delegate);
        }
    }

    private static boolean isPermitted(LocalSkillRecord record, ExternalListFileLoader.Rules rules) {
        if (!rules.visible().isEmpty() && !rules.visible().contains(record.skillId())) {
            return false;
        } else {
            ExternalListFileLoader.Rule rule = rules.versions().get(record.skillId());
            return rule == null || rule.mode() != SkillSyncProperties.Mode.PIN
                    || rule.version().equals(record.resolvedVersion());
        }
    }

    private void verifyPublished(Path source, LocalSkillRecord record) throws IOException {
        SkillPathSafety.SkillContent content = this.paths.inspectSkill(source);
        if (
                !record.localName().equals(source.getFileName().toString())
                || !record.contentDigest().equals(content.contentDigest())
                        || !record.description().equals(content.description())
                                || record.skillMdMtime() != content.skillMdMtime()) {
            throw failure(SkillHubErrorCategory.CHECKSUM_MISMATCH, "published source validation failed");
        }
    }

    private void requireSupported() {
        if (this.unsupportedType != null) {
            throw failure(
                    SkillHubErrorCategory.UNSUPPORTED, "runtime access adapter is unavailable for configured type");
        }
    }

    private static void closeProtection(AutoCloseable protection) {
        SkillHubCloseables.close(protection).ifPresent(failure -> {
            throw new IllegalStateException("Could not release skill source", failure);
        });
    }

    private static SkillHubException failure(SkillHubErrorCategory category, String reason) {
        return new SkillHubException(category, reason);
    }

    /**
     * Handle that pins one resolved skill directory for the lifetime of a business read.
     */
    public final class SourceLease implements AutoCloseable {
        private final Path path;
        private final AutoCloseable protection;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private SourceLease(Path path, AutoCloseable protection) {
            this.path = path;
            this.protection = protection;
        }

        /**
         * Returns the pinned skill directory.
         *
         * @return resolved skill directory
         * @throws IllegalStateException when the lease has already been released
         */
        public Path path() {
            if (this.released.get()) {
                throw new IllegalStateException("Skill source lease is closed");
            } else {
                return this.path;
            }
        }

        @Override
        public void close() {
            if (this.released.compareAndSet(false, true)) {
                try {
                    SkillHubRuntimeAccess.closeProtection(this.protection);
                } finally {
                    SkillHubRuntimeAccess.this.finishSource();
                }
            }
        }
    }
}
