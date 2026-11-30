/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.studio.dsl.contract.SubWorkflowResolver;
import com.openjiuwen.studio.dsl.contract.ToolRegistry;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.exec.WorkflowVariableScope;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Context for IR → {@link com.openjiuwen.core.workflow.Workflow} assembly.
 *
 * @since 0.1.1
 */
public final class IrAssembleContext {
    private final String workflowId;
    private final WorkflowVariableScope variableScope;
    private final NodeBuildContext buildContext;
    private final ToolRegistry toolRegistry;
    private final SubWorkflowResolver subWorkflowResolver;
    private final Function<String, Map<String, Object>> childIrLoader;
    private final IrModelMapping modelMapping;
    private final int nestingDepth;
    private final int maxNestingDepth;
    private final String scopePrefix;
    private final Map<String, Map<String, Object>> nodeConfigBag = new LinkedHashMap<>();

    /**
     * Creates a new IrAssembleContext instance.
     *
     * @param b Builder value
     */
    private IrAssembleContext(Builder b) {
        this.workflowId = b.workflowId;
        this.buildContext = b.buildContext == null ? NodeBuildContext.root(this.workflowId) : b.buildContext;
        this.variableScope =
                b.variableScope == null ? this.buildContext.variableScope() : b.variableScope;
        this.toolRegistry = b.toolRegistry != null ? b.toolRegistry : this.buildContext.toolRegistry();
        this.subWorkflowResolver =
                b.subWorkflowResolver != null ? b.subWorkflowResolver : this.buildContext.subWorkflowResolver();
        this.childIrLoader = b.childIrLoader;
        this.modelMapping = b.modelMapping;
        this.nestingDepth = b.nestingDepth;
        this.maxNestingDepth = b.maxNestingDepth <= 0 ? 8 : b.maxNestingDepth;
        this.scopePrefix = b.scopePrefix == null ? "" : b.scopePrefix;
    }

    /**
     * workflow id.
     *
     * @return String result
     */
    public String workflowId() {
        return workflowId;
    }

    /**
     * variable scope.
     *
     * @return WorkflowVariableScope result
     */
    public WorkflowVariableScope variableScope() {
        return variableScope;
    }

    /**
     * build context.
     *
     * @return NodeBuildContext result
     */
    public NodeBuildContext buildContext() {
        return buildContext;
    }

    /**
     * tool registry.
     *
     * @return ToolRegistry result
     */
    public ToolRegistry toolRegistry() {
        return toolRegistry;
    }

    /**
     * sub workflow resolver.
     *
     * @return SubWorkflowResolver result
     */
    public SubWorkflowResolver subWorkflowResolver() {
        return subWorkflowResolver;
    }

    /**
     * child ir loader.
     *
     * @return Object>> result
     */
    public Function<String, Map<String, Object>> childIrLoader() {
        return childIrLoader;
    }

    /**
     * model mapping.
     *
     * @return IrModelMapping result
     */
    public IrModelMapping modelMapping() {
        return modelMapping;
    }

    /**
     * nesting depth.
     *
     * @return int result
     */
    public int nestingDepth() {
        return nestingDepth;
    }

    /**
     * max nesting depth.
     *
     * @return int result
     */
    public int maxNestingDepth() {
        return maxNestingDepth;
    }

    /**
     * Runtime io scope prefix of the workflow being assembled (dotted executable-id chain of the
     * enclosing sub-workflow nodes; empty at the top level).
     *
     * <p>core 0.1.17 stores sub-workflow node outputs under the caller composite's executable id
     * ({@code <scope>.<nodeId>}) and resolves plain input schemas with that {@code parentId}
     * scoping. The {@code IrMemoryAwareInputs} transformer path receives only the state dump and
     * cannot scope, so refs inside a child workflow must carry {@code <scope>.} to resolve at the
     * dump root.</p>
     *
     * @return dotted scope prefix, empty at the top level
     */
    public String scopePrefix() {
        return scopePrefix;
    }

    /**
     * Record a node configs projection for fidelity observation.
     *
     * @param nodeId component id
     * @param projected redacted configs projection
     */
    public void recordNodeConfig(String nodeId, Map<String, Object> projected) {
        if (nodeId == null || nodeId.isBlank() || projected == null) {
            return;
        }
        nodeConfigBag.put(nodeId, projected);
    }

    /**
     * Assembled node configs projections keyed by component id.
     *
     * @return unmodifiable view
     */
    public Map<String, Map<String, Object>> nodeConfigBag() {
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> e : nodeConfigBag.entrySet()) {
            copy.put(e.getKey(), e.getValue());
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * child.
     *
     * @param childWorkflowId String value
     * @return IrAssembleContext result
     */
    public IrAssembleContext child(String childWorkflowId) {
        return childScoped(childWorkflowId, null);
    }

    /**
     * Child context for a sub-workflow invoked by the composite node {@code scopeSegment}.
     *
     * @param childWorkflowId child workflow id
     * @param scopeSegment enclosing composite node id, or null to inherit
     * @return child context
     */
    public IrAssembleContext childScoped(String childWorkflowId, String scopeSegment) {
        if (nestingDepth + 1 > maxNestingDepth) {
            throw new IrAssembleException(
                    "IR_NESTING_DEPTH",
                    "nested workflow depth exceeds max " + maxNestingDepth);
        }
        NodeBuildContext nested = buildContext.childDepth();
        return builder()
                .workflowId(childWorkflowId)
                .variableScope(nested.variableScope())
                .buildContext(nested)
                .toolRegistry(toolRegistry)
                .subWorkflowResolver(subWorkflowResolver)
                .childIrLoader(childIrLoader)
                .modelMapping(modelMapping)
                .nestingDepth(nestingDepth + 1)
                .maxNestingDepth(maxNestingDepth)
                .scopePrefix(childScopePrefix(scopeSegment))
                .build();
    }

    private String childScopePrefix(String scopeSegment) {
        if (scopeSegment == null || scopeSegment.isBlank()) {
            return scopePrefix;
        }
        return scopePrefix == null || scopePrefix.isBlank() ? scopeSegment : scopePrefix + "." + scopeSegment;
    }

    /**
     * builder.
     *
     * @return Builder result
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Fluent builder for {@link IrAssembleContext}.
     *
     * @since 0.1.1
     */
    public static final class Builder {
        private String workflowId;
        private WorkflowVariableScope variableScope;
        private NodeBuildContext buildContext;
        private ToolRegistry toolRegistry;
        private SubWorkflowResolver subWorkflowResolver;
        private Function<String, Map<String, Object>> childIrLoader;
        private IrModelMapping modelMapping;
        private int nestingDepth;
        private int maxNestingDepth = 8;
        private String scopePrefix;

        /**
         * Sets the workflow id.
         *
         * @param workflowId workflow id
         * @return this builder
         */
        public Builder workflowId(String workflowId) {
            this.workflowId = workflowId;
            return this;
        }

        /**
         * Sets the variable scope.
         *
         * @param variableScope variable scope
         * @return this builder
         */
        public Builder variableScope(WorkflowVariableScope variableScope) {
            this.variableScope = variableScope;
            return this;
        }

        /**
         * Sets the node build context.
         *
         * @param buildContext node build context
         * @return this builder
         */
        public Builder buildContext(NodeBuildContext buildContext) {
            this.buildContext = buildContext;
            return this;
        }

        /**
         * Sets the tool registry.
         *
         * @param toolRegistry tool registry
         * @return this builder
         */
        public Builder toolRegistry(ToolRegistry toolRegistry) {
            this.toolRegistry = toolRegistry;
            return this;
        }

        /**
         * Sets the sub-workflow resolver.
         *
         * @param subWorkflowResolver sub-workflow resolver
         * @return this builder
         */
        public Builder subWorkflowResolver(SubWorkflowResolver subWorkflowResolver) {
            this.subWorkflowResolver = subWorkflowResolver;
            return this;
        }

        /**
         * Sets the child IR loader.
         *
         * @param childIrLoader child IR loader
         * @return this builder
         */
        public Builder childIrLoader(Function<String, Map<String, Object>> childIrLoader) {
            this.childIrLoader = childIrLoader;
            return this;
        }

        /**
         * Sets the model mapping.
         *
         * @param modelMapping model mapping
         * @return this builder
         */
        public Builder modelMapping(IrModelMapping modelMapping) {
            this.modelMapping = modelMapping;
            return this;
        }

        /**
         * Sets the nesting depth.
         *
         * @param nestingDepth nesting depth
         * @return this builder
         */
        public Builder nestingDepth(int nestingDepth) {
            this.nestingDepth = nestingDepth;
            return this;
        }

        /**
         * Sets the max nesting depth.
         *
         * @param maxNestingDepth max nesting depth
         * @return this builder
         */
        public Builder maxNestingDepth(int maxNestingDepth) {
            this.maxNestingDepth = maxNestingDepth;
            return this;
        }

        /**
         * Sets the runtime io scope prefix (enclosing composite executable-id chain).
         *
         * @param scopePrefix dotted prefix, empty at the top level
         * @return this builder
         */
        public Builder scopePrefix(String scopePrefix) {
            this.scopePrefix = scopePrefix;
            return this;
        }

        /**
         * Builds an {@link IrAssembleContext}.
         *
         * @return assembled context
         */
        public IrAssembleContext build() {
            Objects.requireNonNull(workflowId, "workflowId");
            return new IrAssembleContext(this);
        }
    }
}
