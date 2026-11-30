/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.material;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bounded in-memory store for original and derived image assets.
 *
 * <p>Originals are keyed by their content derived asset id, derived assets both by
 * asset id and by the cache key {@code originalVersion|chainKey|encodeKey}. All maps
 * are LRU bounded; eviction is best effort. When the original of a derived asset was
 * evicted, resolution fails with an explicit reason instead of re-encoding a derived
 * image, which would cause a second lossy compression.</p>
 *
 * @since 0.1.3
 */
public final class ImageAssetStore {
    private final Map<String, ResolvedImage> originals;
    private final Map<String, ImageAsset> derived;
    private final Map<String, ImageAsset> derivedByCacheKey;

    /**
     * Create a store with explicit capacities.
     *
     * @param maxOriginals capacity of the original cache
     * @param maxDerived   capacity of the derived caches
     */
    public ImageAssetStore(int maxOriginals, int maxDerived) {
        this.originals = lruMap(maxOriginals);
        this.derived = lruMap(maxDerived);
        this.derivedByCacheKey = lruMap(maxDerived);
    }

    /**
     * Build a synchronized LRU map with the given capacity.
     *
     * @param maxEntries capacity before eldest entries are removed
     * @param <V>        asset value type
     * @return synchronized access ordered map
     */
    private static <V extends AssetEntry> Map<String, V> lruMap(int maxEntries) {
        return Collections.synchronizedMap(new AccessOrderedMap<V>(maxEntries));
    }

    /**
     * Access ordered map that evicts its eldest entry beyond a capacity.
     *
     * @param <V> asset value type
     */
    private static final class AccessOrderedMap<V extends AssetEntry> extends LinkedHashMap<String, V> {
        private static final long serialVersionUID = 1L;

        private final int maxEntries;

        /**
         * Create an access ordered map with an eviction capacity.
         *
         * @param maxEntries capacity before eldest entries are removed
         */
        private AccessOrderedMap(int maxEntries) {
            super(16, 0.75f, true);
            this.maxEntries = maxEntries;
        }

        /**
         * Evict the eldest entry once the configured capacity is exceeded.
         *
         * @param eldest least recently accessed entry
         * @return true when the eldest entry must be dropped
         */
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
            return size() > maxEntries;
        }
    }

    /**
     * Store or refresh an original asset.
     *
     * @param image resolved original
     */
    public void putOriginal(ResolvedImage image) {
        originals.put(image.assetId(), image);
    }

    /**
     * Look up an original asset.
     *
     * @param assetId original asset identifier
     * @return the original or null when absent
     */
    public ResolvedImage getOriginal(String assetId) {
        return originals.get(assetId);
    }

    /**
     * Look up a derived asset by identifier.
     *
     * @param assetId derived asset identifier
     * @return the derived asset or null when absent
     */
    public ImageAsset getDerived(String assetId) {
        return derived.get(assetId);
    }

    /**
     * Look up a derived asset by its full cache key.
     *
     * @param cacheKey key from {@link #cacheKey(String, String, String)}
     * @return the cached derived asset or null on a miss
     */
    public ImageAsset findCached(String cacheKey) {
        return derivedByCacheKey.get(cacheKey);
    }

    /**
     * Store a derived asset under its identifier and cache key.
     *
     * @param cacheKey key from {@link #cacheKey(String, String, String)}
     * @param asset    derived asset
     */
    public void putDerived(String cacheKey, ImageAsset asset) {
        derived.put(asset.assetId(), asset);
        derivedByCacheKey.put(cacheKey, asset);
    }

    /**
     * Compose the cache key for a derived asset request.
     *
     * @param originalVersion content digest of the immutable original
     * @param chainKey        canonical transform chain key
     * @param encodeKey       encode options key
     * @return the full cache key
     */
    public String cacheKey(String originalVersion, String chainKey, String encodeKey) {
        return originalVersion + "|" + chainKey + "|" + encodeKey;
    }

    /**
     * Return the number of cached originals.
     *
     * @return original cache size
     */
    public int originalCount() {
        return originals.size();
    }

    /**
     * Return the number of cached derived assets.
     *
     * @return derived cache size
     */
    public int derivedCount() {
        return derived.size();
    }
}
