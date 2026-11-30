/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubRuntimeAccess;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubErrorCategory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubSearchResult;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider;

import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;

/**
 * 技能中心访问面的宿主侧解析（skill_hub_search / skill_hub_install 的数据来源）。
 *
 * <p>优先用 ext 的运行期访问组件 {@link SkillHubRuntimeAccess}：
 * {@code openjiuwen.service.middleware.skillhub.runtime-access.enabled=true} 时由 ext 自动装配
 * 按 {@code openjiuwen.service.middleware.skillhub.*}（地址、鉴权方式、凭据、下载暂存目录）建好并启动，
 * 缺省对接 openJiuwen 社区技能中心。对接别的技能中心：实现 {@link SkillHubRuntimeProvider}，
 * 自己声明一个 {@link SkillHubRuntimeAccess} Bean（ext 自动装配随即让位），这里不用改。</p>
 *
 * <p>组件缺席时回落 {@link ServiceLoader}（原有行为，供不经 Spring 装配的宿主）；两者都没有时返回
 * null，两件工具报“未配置”。</p>
 *
 * @since 0.1.4
 */
public final class DaSkillHubAccess {
    private DaSkillHubAccess() {
    }

    /**
     * 解析技能中心访问面。
     *
     * @param access ext 运行期访问组件（Spring Bean；可 null）
     * @return 规范层 SPI 视图；都缺席时为 null
     */
    public static SkillHubRuntimeProvider resolve(final SkillHubRuntimeAccess access) {
        if (access != null) {
            return new AccessView(access);
        }
        return ServiceLoader.load(SkillHubRuntimeProvider.class).findFirst().orElse(null);
    }

    /**
     * ext 运行期访问组件的 SPI 视图：检索 / 单个下载（含完整性校验）委托组件；生命周期归 Spring
     * （组件由自动装配启动、随容器关闭），这里的 start / stop 不做事。
     */
    static final class AccessView implements SkillHubRuntimeProvider {
        private final SkillHubRuntimeAccess access;

        AccessView(final SkillHubRuntimeAccess access) {
            this.access = access;
        }

        @Override
        public List<SkillHubSearchResult> search(final String keyword) {
            return access.search(keyword);
        }

        @Override
        public Path download(final String skillId) {
            return access.download(skillId);
        }

        @Override
        public boolean verify(final Path skillPath) {
            return access.verify(skillPath);
        }

        @Override
        public void start(final SkillHubConfig config, final String decryptedToken) {
            // 生命周期归 Spring：组件已由 ext 自动装配启动
        }

        @Override
        public boolean download(final SkillHubConfig config, final String decryptedToken) {
            throw new SkillHubException(SkillHubErrorCategory.UNSUPPORTED,
                    "startup batch download is not used by DA - install skills one by one via skill_hub_install");
        }

        @Override
        public void stop() {
            // 生命周期归 Spring：组件随容器关闭
        }
    }
}
