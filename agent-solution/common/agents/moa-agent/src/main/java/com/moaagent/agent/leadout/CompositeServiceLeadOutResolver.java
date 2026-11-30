/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;

/**
 * CompositeServiceLeadOutResolver
 *
 * @since 2026-10-06
 */
public final class CompositeServiceLeadOutResolver implements ServiceLeadOutResolver {
    private static final Logger LOG = LoggerFactory.getLogger(CompositeServiceLeadOutResolver.class);

    private final List<ServiceLeadOutResolver> resolvers;
    private final ServiceLeadOutPolicy.Options policy;

    public CompositeServiceLeadOutResolver(List<ServiceLeadOutResolver> resolvers) {
        this(resolvers, ServiceLeadOutPolicy.Options.DEFAULT);
    }

    public CompositeServiceLeadOutResolver(List<ServiceLeadOutResolver> resolvers,
            ServiceLeadOutPolicy.Options policy) {
        this.resolvers = List.copyOf(resolvers);
        this.policy = java.util.Objects.requireNonNull(policy);
    }

    @Override
    public Optional<ServiceLeadOut> resolve(ServiceLeadOutContext context) {
        for (ServiceLeadOutResolver resolver : resolvers) {
            if (Thread.currentThread().isInterrupted()) {
                return Optional.empty();
            }
            try {
                var resolved = resolver.resolve(context).map(result -> ServiceLeadOutPolicy.filter(result,
                        context, policy))
                        .filter(result -> !result.items().isEmpty());
                if (resolved.isPresent()) {
                    return resolved;
                }
            } catch (CancellationException exception) {
                throw exception;
            } catch (IllegalArgumentException | IllegalStateException exception) {
                LOG.warn("[MOA-LEAD-OUT] action=fallback errorType={}", exception.getClass().getSimpleName());
            } catch (RuntimeException exception) {
                LOG.warn("[MOA-LEAD-OUT] action=resolver_failed errorType={}", exception.getClass().getSimpleName());
            }
        }
        return Optional.empty();
    }
}
