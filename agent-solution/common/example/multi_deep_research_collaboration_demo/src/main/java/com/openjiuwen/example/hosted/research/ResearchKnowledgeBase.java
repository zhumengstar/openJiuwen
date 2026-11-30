/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.hosted.research;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.core.io.Resource;

import java.io.IOException;
import java.io.InputStream;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Read-only, packaged research material. No web-search service or working-tree file is required.
 *
 * @since 0.1.1
 */
public final class ResearchKnowledgeBase {
    private final List<Source> sources;
    private final Map<String, Source> byId;

    private ResearchKnowledgeBase(List<Source> sources) {
        this.sources = List.copyOf(sources);
        Map<String, Source> index = new LinkedHashMap<>();
        for (Source source : sources) {
            if (!isValidSource(source) || index.putIfAbsent(source.id(), source) != null) {
                throw new IllegalStateException("Knowledge base contains an incomplete or duplicate source");
            }
        }
        if (index.isEmpty()) {
            throw new IllegalStateException("Knowledge base must not be empty");
        }
        this.byId = Map.copyOf(index);
    }

    private static boolean isValidSource(Source source) {
        if (source.id() == null || source.id().isBlank()) {
            return false;
        }
        if (source.product() == null || source.title() == null || source.url() == null) {
            return false;
        }
        if (source.summary() == null || source.keywords() == null || source.facts() == null) {
            return false;
        }
        return source.limitations() != null && source.planningEstimate() != null;
    }

    /**
     * Load packaged source records from a resource.
     *
     * @param resource JSON resource containing source records
     * @return validated knowledge base
     * @throws IOException when the resource cannot be read
     */
    public static ResearchKnowledgeBase load(Resource resource) throws IOException {
        try (InputStream input = resource.getInputStream()) {
            List<Source> sources = new ObjectMapper().readValue(input, new TypeReference<List<Source>>() {
            });
            return new ResearchKnowledgeBase(sources);
        }
    }

    /**
     * Search source summaries by product and keyword.
     *
     * @param query free-text query
     * @param product product filter or {@code all}
     * @return matching source summaries
     */
    public List<Map<String, Object>> search(String query, String product) {
        String normalized = query.toLowerCase(Locale.ROOT);
        return sources.stream().filter(source -> "all".equals(product) || source.product().equals(product))
                .filter(source -> score(source, normalized) > 0)
                .sorted(Comparator.<Source>comparingInt(source -> score(source, normalized)).reversed())
                .map(source -> Map.<String, Object>of("source_id", source.id(), "product", source.product(), "title",
                        source.title(), "url", source.url(), "summary", source.summary()))
                .toList();
    }

    /**
     * Read one complete source record.
     *
     * @param id source identifier
     * @return source record
     */
    public Source read(String id) {
        Source source = byId.get(id);
        if (source == null) {
            throw new IllegalArgumentException("Unknown source_id: " + id);
        }
        return source;
    }

    private static int score(Source source, String query) {
        int score = query.contains(source.product().toLowerCase(Locale.ROOT)) ? 5 : 0;
        for (String keyword : source.keywords()) {
            if (query.contains(keyword.toLowerCase(Locale.ROOT))) {
                score++;
            }
        }
        return score;
    }

    public record Source(String id, String product, String title, List<String> keywords, String url, String summary,
            List<String> facts, List<String> limitations, PlanningEstimate planningEstimate) {
    }

    /**
     * Illustrative internal planning inputs, never an official vendor quotation or benchmark. */
    public record PlanningEstimate(String currency, String basis, int monthlyInfrastructure, int monthlyOperations,
            int oneTimeMigration) {
    }
}
