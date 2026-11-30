/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

import com.openjiuwen.gateway.config.ModelConfigEntity;
import com.openjiuwen.gateway.config.ModelConfigRepository;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RouteService 平台默认解析单测（2026-10-25）。
 *
 * <p><b>针对的缺陷</b>：代理链路（{@code LlmProxyController.chooseModel}）原先用
 * {@code findDefaultActiveLlm()} 兜底，**要求 model_config 里必须存在 is_default=1 的行**；
 * 管理面漏设「默认」即返 null ⇒ 子智能体拿到 error、content 为空，表现为
 * 「骨架生成失败（OUTLINE_UNPARSEABLE：响应为空）」，界面上完全看不出是模型没配。
 *
 * <p><b>修法</b>：兜底改用 {@link RouteService#platformDefaultConfig()}——口径与
 * {@code ModelRouter} 的回落链（{@link RouteService#platformDefault()}）一致：
 * 默认优先，否则取第一个 active 平台模型，**不要求 is_default 行存在**。
 *
 * <p>本用例钉住三件事：①无默认标记时仍返回第一个 active（修复本身）；②有默认标记时默认胜出；
 * ③用户自建模型永不作为平台默认（密钥边界）。外加一条「两个入口同口径」守卫上面的抽取重构。
 */
class RouteServiceTest {
    private final FakeModelRepo repo = new FakeModelRepo();

    /**
     * 构造函数不触发 seedIfEmpty（那在 @PostConstruct wire() 里），故直接 new 即可。
     *
     * @return 未触发种子初始化的服务实例，各用例独立使用。
     */
    private RouteService service() {
        return new RouteService(new FakeRouteRepo(), repo, encrypted -> encrypted);
    }

    private static ModelConfigEntity model(String id, String modelName, boolean isDefault, String userId) {
        return model(id, modelName, isDefault, userId, RouteService.CATEGORY_LLM);
    }

    private static ModelConfigEntity model(String id, String modelName, boolean isDefault, String userId,
                                           String category) {
        ModelConfigEntity m = new ModelConfigEntity();
        m.setId(id);
        m.setName(id);
        m.setProvider("openai");
        m.setModel(modelName);
        m.setApiBase("https://example.invalid/v1");
        m.setApiKeyEncrypted("enc-" + id);
        m.setStatus("active");
        m.setDefault(isDefault);
        m.setUserId(userId);
        m.setCategory(category);
        return m;
    }

    /**
     * ① 修复本身：没有任何 is_default 行时，兜底仍要给出第一个 active 模型，而不是返空。
     */
    @Test
    void platformDefaultConfig_noDefaultFlag_stillReturnsFirstActive() {
        ModelConfigEntity first = model("m1", "qwen-max", false, null);
        repo.active.add(first);
        repo.active.add(model("m2", "glm-4", false, null));

        Optional<ModelConfigEntity> picked = service().platformDefaultConfig();

        assertTrue(picked.isPresent(), "无 is_default 行时不得返空——这正是「自由写作大纲恒失败」的根因");
        assertSame(first, picked.get(), "无默认标记时应取第一个 active 行");
    }

    /**
     * ② 有默认标记时，默认优先于列表顺序。
     */
    @Test
    void platformDefaultConfig_defaultFlagWinsOverOrder() {
        repo.active.add(model("m1", "qwen-max", false, null));
        ModelConfigEntity flagged = model("m2", "glm-4", true, null);
        repo.active.add(flagged);

        assertSame(flagged, service().platformDefaultConfig().orElseThrow());
    }

    /**
     * ③ 密钥边界：用户自建模型（userId 非空）永不作为平台默认——即便它被标了默认。
     */
    @Test
    void excludesUserOwnedModels() {
        repo.active.add(model("u1", "user-model", true, "user-42"));
        ModelConfigEntity platform = model("p1", "platform-model", false, null);
        repo.active.add(platform);

        assertSame(platform, service().platformDefaultConfig().orElseThrow());
    }

    /**
     * ④ 一条 active 都没有 → 空（调用方自行回落环境变量/boot）。
     */
    @Test
    void platformDefaultConfig_noActiveRows_isEmpty() {
        assertTrue(service().platformDefaultConfig().isEmpty());
    }

    /**
     * ⑤ 守卫抽取重构：Route 入口与实体入口必须同口径（否则 ModelRouter 与代理链又会分歧）。
     */
    @Test
    void platformDefault_agreesWithPlatformDefaultConfig() {
        repo.active.add(model("m1", "qwen-max", false, null));
        repo.active.add(model("m2", "glm-4", true, null));
        RouteService svc = service();

        assertEquals(svc.platformDefaultConfig().orElseThrow().getModel(),
                svc.platformDefault().orElseThrow().model());
    }

    /**
     * ⑥ category 限定版：必须跳过排在前面、否则会胜出的非 llm 行（代理端点是对话调用）。
     */
    @Test
    void platformDefaultConfigWithCategory_skipsNonLlmRow() {
        ModelConfigEntity embed = model("e1", "bge-m3", false, null, "embedding");
        ModelConfigEntity llm = model("l1", "qwen-max", false, null);
        repo.active.add(embed);
        repo.active.add(llm);
        RouteService svc = service();

        // 不限定 category（ModelRouter 回落链口径）→ 取第一个，是 embedding 行
        assertSame(embed, svc.platformDefaultConfig().orElseThrow());
        // 限定 llm（代理兜底口径）→ 跳过 embedding，取 llm 行
        assertSame(llm, svc.platformDefaultConfig(RouteService.CATEGORY_LLM).orElseThrow());
    }

    /**
     * ⑦ 限定 category 但该类一条 active 都没有 → 降级回不过滤口径，**不得静默返空**。
     */
    @Test
    void categoryFallbackToUnfiltered() {
        ModelConfigEntity embed = model("e1", "bge-m3", false, null, "embedding");
        repo.active.add(embed);

        assertSame(embed, service().platformDefaultConfig(RouteService.CATEGORY_LLM).orElseThrow());
    }

    /** ModelConfigRepository fake：只喂 active 行，本用例不触达的方法一律抛。 */
    private static final class FakeModelRepo implements ModelConfigRepository {
        final List<ModelConfigEntity> active = new ArrayList<>();

        @Override
        public List<ModelConfigEntity> findByStatus(String status) {
            return "active".equals(status) ? active : List.of();
        }

        // ---- 以下本用例不用 ----
        @Override
        public ModelConfigEntity save(ModelConfigEntity e) {
            throw new UnsupportedOperationException();
        }
        @Override
        public Optional<ModelConfigEntity> findById(String id) {
            throw new UnsupportedOperationException();
        }
        @Override
        public List<ModelConfigEntity> findAll() {
            throw new UnsupportedOperationException();
        }
        @Override
        public void deleteById(String id) {
            throw new UnsupportedOperationException();
        }
        @Override
        public void delete(ModelConfigEntity e) {
            throw new UnsupportedOperationException();
        }
        @Override
        public long count() {
            throw new UnsupportedOperationException();
        }
        @Override
        public boolean existsById(String id) {
            throw new UnsupportedOperationException();
        }
        @Override
        public List<ModelConfigEntity> findByStatusAndCategory(String s, String c) {
            throw new UnsupportedOperationException();
        }
        @Override
        public List<ModelConfigEntity> findByStatusAndIsDefaultTrueAndCategory(String s, String c) {
            throw new UnsupportedOperationException();
        }
        @Override
        public List<ModelConfigEntity> findActiveByRoleContaining(String role) {
            throw new UnsupportedOperationException();
        }
        @Override
        public List<ModelConfigEntity> findByUserId(String userId) {
            throw new UnsupportedOperationException();
        }
        @Override
        public List<ModelConfigEntity> findByUserSelectableTrueAndStatus(String status) {
            throw new UnsupportedOperationException();
        }
    }

    /**
     * ModelRouteConfigRepository fake：platformDefault 链路不读路由表，全抛。
     */
    private static final class FakeRouteRepo implements ModelRouteConfigRepository {
        @Override
        public ModelRouteConfigEntity save(ModelRouteConfigEntity e) {
            throw new UnsupportedOperationException();
        }
        @Override
        public Optional<ModelRouteConfigEntity> findById(String id) {
            throw new UnsupportedOperationException();
        }
        @Override
        public List<ModelRouteConfigEntity> findAll() {
            throw new UnsupportedOperationException();
        }
        @Override
        public void deleteById(String id) {
            throw new UnsupportedOperationException();
        }
        @Override
        public void delete(ModelRouteConfigEntity e) {
            throw new UnsupportedOperationException();
        }
        @Override
        public long count() {
            throw new UnsupportedOperationException();
        }
        @Override
        public boolean existsById(String id) {
            throw new UnsupportedOperationException();
        }
        @Override
        public List<ModelRouteConfigEntity> findByRouteKey(String routeKey) {
            throw new UnsupportedOperationException();
        }
    }
}
