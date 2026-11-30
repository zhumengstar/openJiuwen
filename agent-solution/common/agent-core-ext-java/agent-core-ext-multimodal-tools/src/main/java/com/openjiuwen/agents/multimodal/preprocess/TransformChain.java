/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.preprocess;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable ordered list of transform operations composed from the original image.
 *
 * @param ops operations in application order
 * @since 0.1.3
 */
public record TransformChain(List<TransformOp> ops) {

    private static final TransformChain IDENTITY = new TransformChain(List.of());

    /**
     * Copy the operations into an unmodifiable list.
     */
    public TransformChain {
        ops = List.copyOf(ops);
    }

    /**
     * Return the empty chain.
     *
     * @return identity chain
     */
    public static TransformChain identity() {
        return IDENTITY;
    }

    /**
     * Append one operation, returning a new chain.
     *
     * @param op operation to append
     * @return new chain with the operation added
     */
    public TransformChain append(TransformOp op) {
        List<TransformOp> next = new ArrayList<>(ops);
        next.add(op);
        return new TransformChain(Collections.unmodifiableList(next));
    }

    /**
     * Return the stable cache key of the chain.
     *
     * @return joined operation keys, {@code identity} when empty
     */
    public String canonicalKey() {
        if (ops.isEmpty()) {
            return "identity";
        }
        StringBuilder builder = new StringBuilder();
        for (TransformOp op : ops) {
            if (builder.length() > 0) {
                builder.append('|');
            }
            builder.append(op.key());
        }
        return builder.toString();
    }

    /**
     * Tell whether the chain has no operations.
     *
     * @return true when empty
     */
    public boolean isIdentity() {
        return ops.isEmpty();
    }
}
