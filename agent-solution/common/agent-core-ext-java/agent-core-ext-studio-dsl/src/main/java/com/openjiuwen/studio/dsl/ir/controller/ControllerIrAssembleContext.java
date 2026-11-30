/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import com.openjiuwen.studio.dsl.ir.IrModelMapping;

/**
 * 控制器 IR 装配上下文（§7 §2.2 入参表）。
 * maxDepth/parallelism 非法值 build 即失败。
 * modelMapping 可选：Workflow 挂载校验时注入的 §4 模型映射；bundle 入口会将其与 bundle 自带映射
 * 合并（context 按 model id 覆盖 bundle，host overlay 再覆盖），非 bundle 入口直接使用；缺省按空映射。
 *
 * @since 0.1.2
 */
public final class ControllerIrAssembleContext {
    private final String rootIrPath;
    private final ControllerIrSource irSource;
    private final IrModelMapping modelMapping;
    private final int maxDepth;
    private final int parallelism;

    private ControllerIrAssembleContext(Builder b) {
        this.rootIrPath = b.rootIrPath;
        this.irSource = b.irSource;
        this.modelMapping = b.modelMapping;
        this.maxDepth = b.maxDepth;
        this.parallelism = b.parallelism;
    }

    /**
     * 新建上下文构建器：maxDepth 缺省 64、parallelism 缺省 1。
     *
     * @return 上下文构建器
     */
    public static Builder builder() {
        return new Builder();
    }

    public String rootIrPath() {
        return rootIrPath;
    }

    public ControllerIrSource irSource() {
        return irSource;
    }

    /**
     * Workflow 挂载校验用模型映射；null 表示按空映射（缺省语义）。
     *
     * @return 模型映射；未注入时为 null
     */
    public IrModelMapping modelMapping() {
        return modelMapping;
    }

    public int maxDepth() {
        return maxDepth;
    }

    public int parallelism() {
        return parallelism;
    }

    /** 上下文构建器：maxDepth 缺省 64、parallelism 缺省 1；非法值 build 即失败。 */
    public static final class Builder {
        private String rootIrPath;
        private ControllerIrSource irSource;
        private IrModelMapping modelMapping;
        private int maxDepth = 64;
        private int parallelism = 1;

        private Builder() {
        }

        /**
         * 设置根 IR 路径。
         *
         * @param rootIrPath 根 IR 路径
         * @return 当前构建器
         */
        public Builder rootIrPath(String rootIrPath) {
            this.rootIrPath = rootIrPath;
            return this;
        }

        /**
         * 设置子 IR 引用解析源。
         *
         * @param irSource 子 IR 引用解析源
         * @return 当前构建器
         */
        public Builder irSource(ControllerIrSource irSource) {
            this.irSource = irSource;
            return this;
        }

        /**
         * 设置 Workflow 挂载校验用模型映射。
         *
         * @param modelMapping 模型映射；null 按空映射处理
         * @return 当前构建器
         */
        public Builder modelMapping(IrModelMapping modelMapping) {
            this.modelMapping = modelMapping;
            return this;
        }

        /**
         * 设置引用递归深度上限。
         *
         * @param maxDepth 深度上限，须大于等于 1
         * @return 当前构建器
         */
        public Builder maxDepth(int maxDepth) {
            this.maxDepth = maxDepth;
            return this;
        }

        /**
         * 设置装配并行度。
         *
         * @param parallelism 并行度，须大于等于 1
         * @return 当前构建器
         */
        public Builder parallelism(int parallelism) {
            this.parallelism = parallelism;
            return this;
        }

        /**
         * 构建上下文：校验 maxDepth / parallelism 合法后返回新实例。
         *
         * @return 装配上下文
         * @throws IllegalArgumentException maxDepth 或 parallelism 小于 1
         */
        public ControllerIrAssembleContext build() {
            if (maxDepth < 1) {
                throw new IllegalArgumentException("maxDepth 必须 >= 1: " + maxDepth);
            }
            if (parallelism < 1) {
                throw new IllegalArgumentException("parallelism 必须 >= 1: " + parallelism);
            }
            return new ControllerIrAssembleContext(this);
        }
    }
}
