/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.material;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.multimodal.preprocess.TransformChain;
import com.openjiuwen.agents.multimodal.preprocess.TransformOp;

import org.junit.jupiter.api.Test;

/**
 * Unit tests of the bounded asset store.
 *
 * @since 0.1.3
 */
class ImageAssetStoreTest {
    /**
     * Build a minimal original material fixture with the given id.
     *
     * @param assetId asset identifier
     * @return an original asset fixture
     */
    private static ResolvedImage original(String assetId) {
        return new ResolvedImage(assetId, "v-" + assetId, new byte[]{1}, "png", 2, 2, false, 1);
    }

    /**
     * Build a minimal derived asset fixture.
     *
     * @param assetId         asset identifier
     * @param originalAssetId identifier of the original asset
     * @param chain           transform chain applied to the original
     * @return a derived asset fixture
     */
    private static ImageAsset derived(String assetId, String originalAssetId, TransformChain chain) {
        return new ImageAsset(assetId, "v-" + assetId, "png", 1, 1, originalAssetId, chain, "auto:0.85", new byte[]{2});
    }

    @Test
    void storesAndReturnsOriginals() {
        ImageAssetStore store = new ImageAssetStore(4, 4);
        store.putOriginal(original("img-a"));
        assertThat(store.getOriginal("img-a")).isNotNull();
        assertThat(store.getOriginal("img-b")).isNull();
        assertThat(store.originalCount()).isEqualTo(1);
    }

    @Test
    void derivedCacheKeyRoundTrip() {
        ImageAssetStore store = new ImageAssetStore(4, 4);
        TransformChain chain = TransformChain.identity().append(new TransformOp.Crop(0, 0, 1, 1));
        ImageAsset asset = derived("img-d", "img-a", chain);
        String cacheKey = store.cacheKey("v-img-a", chain.canonicalKey(), "auto:0.85");
        assertThat(store.findCached(cacheKey)).isNull();
        store.putDerived(cacheKey, asset);
        assertThat(store.findCached(cacheKey)).isSameAs(asset);
        assertThat(store.getDerived("img-d")).isSameAs(asset);
    }

    @Test
    void evictsEldestOriginalBeyondCapacity() {
        ImageAssetStore store = new ImageAssetStore(2, 8);
        store.putOriginal(original("img-1"));
        store.putOriginal(original("img-2"));
        store.putOriginal(original("img-3"));
        assertThat(store.originalCount()).isEqualTo(2);
        assertThat(store.getOriginal("img-1")).isNull();
        assertThat(store.getOriginal("img-3")).isNotNull();
    }

    @Test
    void evictsEldestDerivedBeyondCapacity() {
        ImageAssetStore store = new ImageAssetStore(8, 2);
        TransformChain chain = TransformChain.identity();
        store.putDerived("k1", derived("img-d1", "img-a", chain));
        store.putDerived("k2", derived("img-d2", "img-a", chain));
        store.putDerived("k3", derived("img-d3", "img-a", chain));
        assertThat(store.derivedCount()).isEqualTo(2);
        assertThat(store.getDerived("img-d1")).isNull();
        assertThat(store.findCached("k3")).isNotNull();
    }
}
