/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.agentscopehotel.agent.tool;

import io.agentscope.core.tool.ToolParam;

/**
 * Optional policy filters and pagination for {@code hotel_search}.
 *
 * <p>Grouping these fields keeps the tool signature within the project limit of five
 * parameters. All fields are optional; a {@code null} search call means "no filtering and
 * first page".
 *
 * @since 2026-11-04
 */
public class SearchFilters {
    @ToolParam(name = "maxPricePerNight",
        description = "Max price per night in CNY; omit or 0 to ignore",
        required = false)
    private Double maxPricePerNight;

    @ToolParam(name = "minStar",
        description = "Minimum star rating 2..5; omit or 0 to ignore",
        required = false)
    private Integer minStar;

    @ToolParam(name = "brandWhitelist",
        description = "Comma-separated allowed brands; blank to ignore",
        required = false)
    private String brandWhitelist;

    @ToolParam(name = "keyword",
        description = "Comma-separated district / landmark / facility keywords",
        required = false)
    private String keyword;

    @ToolParam(name = "pageNum",
        description = "Page number, 1-based; omit for the first page",
        required = false)
    private Integer pageNum;

    public Double getMaxPricePerNight() {
        return maxPricePerNight;
    }

    public void setMaxPricePerNight(Double maxPricePerNight) {
        this.maxPricePerNight = maxPricePerNight;
    }

    public Integer getMinStar() {
        return minStar;
    }

    public void setMinStar(Integer minStar) {
        this.minStar = minStar;
    }

    public String getBrandWhitelist() {
        return brandWhitelist;
    }

    public void setBrandWhitelist(String brandWhitelist) {
        this.brandWhitelist = brandWhitelist;
    }

    public String getKeyword() {
        return keyword;
    }

    public void setKeyword(String keyword) {
        this.keyword = keyword;
    }

    public Integer getPageNum() {
        return pageNum;
    }

    public void setPageNum(Integer pageNum) {
        this.pageNum = pageNum;
    }
}
