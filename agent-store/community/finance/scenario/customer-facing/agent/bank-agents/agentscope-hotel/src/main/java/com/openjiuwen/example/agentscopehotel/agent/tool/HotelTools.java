/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.agentscopehotel.agent.tool;

import com.openjiuwen.example.agentscopehotel.agent.mock.Hotel;
import com.openjiuwen.example.agentscopehotel.agent.mock.MockHotelInventory;
import com.openjiuwen.example.agentscopehotel.agent.mock.Room;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * AgentScope tool set for the hotel scenario. All three tools live inside a single class so
 * the AgentScope {@code Toolkit} registers them via a single {@code registerTool(new HotelTools(inventory))}
 * call.
 *
 * <ul>
 *   <li>{@code hotel_search} — pure read; returns up to 6 candidate hotels for a city.</li>
 *   <li>{@code hotel_detail} — pure read; returns header + room offers for one hotel.</li>
 *   <li>{@code book_hotel}   — pretends to write; guarded by an {@code addAskRule} in
 *       {@code HotelAgentDefinition} so AgentScope emits a {@code RequireUserConfirmEvent}
 *       and the openJiuwen AgentScope adapter surfaces it as a
 *       {@code TYPE_INTERRUPT kind=confirmation} across A2A.</li>
 * </ul>
 *
 * <p>This class has no Spring dependency and lives in the {@code agent/} package to
 * respect the openJiuwen convention (library tier is Spring-free).
 *
 * @since 2026-08-25
 */
public final class HotelTools {
    private static final int MAX_RECOMMENDATIONS = 6;

    private final MockHotelInventory inventory;

    /**
     * Constructs the tool set backed by a shared inventory instance.
     *
     * @param inventory hotel inventory (constructed once per process, immutable after build)
     */
    public HotelTools(MockHotelInventory inventory) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
    }

    /**
     * Searches for candidate hotels in a city, optionally filtered by corporate-travel policy
     * (maximum price per night, minimum star rating, brand whitelist) and free-text keywords
     * matching district or facility tags.
     *
     * @param cityName the target city (Chinese or English spelling accepted)
     * @param checkIn  check-in date (yyyy-MM-dd); currently echoed only
     * @param checkOut check-out date (yyyy-MM-dd); currently echoed only
     * @param filters  optional policy filters (max price / min star / brand whitelist / keyword)
     *                 and pagination (pageNum); {@code null} means no filtering and first page
     * @return structured result with a {@code ok} flag and, on success, a {@code hotels} list
     */
    @Tool(name = "hotel_search",
        description = "List candidate hotels for a city + date range, optionally filtered by "
            + "corporate-travel policy (max price / min star / brand whitelist) and free-text "
            + "keywords. Returns up to " + MAX_RECOMMENDATIONS + " hotels PER PAGE. "
            + "Use filters.pageNum to paginate: pageNum=1 returns the first page, pageNum=2 the "
            + "second, etc. The response includes totalMatched, pageNum, pageSize, hasMore, "
            + "nextPageNum so the caller can decide whether to request another page.")
    public Map<String, Object> hotelSearch(
        @ToolParam(name = "cityName", description = "Target city (Chinese or English)")
        String cityName,
        @ToolParam(name = "checkIn", description = "Check-in date yyyy-MM-dd", required = false)
        String checkIn,
        @ToolParam(name = "checkOut", description = "Check-out date yyyy-MM-dd", required = false)
        String checkOut,
        @ToolParam(name = "filters",
            description = "Optional filters: maxPricePerNight / minStar / brandWhitelist / "
                + "keyword / pageNum",
            required = false)
        SearchFilters filters) {
        List<Hotel> cityHotels = inventory.hotelsInCity(cityName);
        if (cityHotels.isEmpty()) {
            return failure("未识别的城市或无库存：" + (cityName == null ? "" : cityName));
        }

        SearchFilters safeFilters = filters == null ? new SearchFilters() : filters;
        Double maxPricePerNight = safeFilters.getMaxPricePerNight();
        Integer minStar = safeFilters.getMinStar();
        double maxPrice = maxPricePerNight == null ? 0d : maxPricePerNight;
        int minStarValue = minStar == null ? 0 : minStar;
        List<String> allowedBrands = splitCsv(safeFilters.getBrandWhitelist());
        List<String> keywords = splitCsv(safeFilters.getKeyword());

        // 硬过滤:所有 policy(价格上限/最低星级/协议品牌)与 keyword 不符合的酒店
        // 直接不返回给 LLM。工具层就把用户约束落实到位,不给 LLM 二次筛选留操作空间。
        // 用户显式约束 = 硬约束;LLM 只负责如实呈现工具返回的候选。
        List<Map<String, Object>> allMatched = new ArrayList<>();
        for (Hotel h : cityHotels) {
            boolean isPriceOk = maxPrice <= 0 || h.lowestPrice() <= maxPrice;
            boolean isStarOk = minStarValue <= 0 || h.star() >= minStarValue;
            boolean isBrandOk = allowedBrands.isEmpty() || allowedBrands.contains(h.brand());
            boolean isKeywordOk = matchesKeywords(h, keywords);
            if (!(isPriceOk && isStarOk && isBrandOk && isKeywordOk)) {
                continue;
            }
            allMatched.add(summarize(h, true));
        }

        // 分页:按 pageNum (1-based) 截取 MAX_RECOMMENDATIONS 条。
        // 供 "换一批" / "下一页" 语义使用 —— LLM 从上一轮响应里读 hasMore/nextPageNum,
        // 用户说 "换一批" 就在下一轮调用时把 pageNum 传成 nextPageNum。
        int totalMatched = allMatched.size();
        Integer pageNum = safeFilters.getPageNum();
        int page = pageNum == null || pageNum < 1 ? 1 : pageNum;
        int fromIndex = Math.min((page - 1) * MAX_RECOMMENDATIONS, totalMatched);
        int toIndex = Math.min(fromIndex + MAX_RECOMMENDATIONS, totalMatched);
        List<Map<String, Object>> pageHotels = allMatched.subList(fromIndex, toIndex);
        boolean hasMore = toIndex < totalMatched;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("cityName", cityName);
        out.put("checkIn", checkIn);
        out.put("checkOut", checkOut);
        out.put("hotels", pageHotels);
        out.put("totalMatched", totalMatched);
        out.put("totalReturned", pageHotels.size());
        out.put("pageNum", page);
        out.put("pageSize", MAX_RECOMMENDATIONS);
        out.put("hasMore", hasMore);
        if (hasMore) {
            out.put("nextPageNum", page + 1);
        }
        return out;
    }

    /**
     * Returns the full header + room offers for a specific hotel.
     *
     * @param hotelId hotel identifier (as returned by {@code hotel_search})
     * @param checkIn check-in date yyyy-MM-dd; currently echoed only
     * @param checkOut check-out date yyyy-MM-dd; currently echoed only
     * @return structured result with hotel header and rooms list
     */
    @Tool(name = "hotel_detail",
        description = "Given a hotelId, return the hotel header fields plus the list of "
            + "room offers.")
    public Map<String, Object> hotelDetail(
        @ToolParam(name = "hotelId", description = "Hotel identifier from hotel_search")
        String hotelId,
        @ToolParam(name = "checkIn", description = "Check-in date yyyy-MM-dd", required = false)
        String checkIn,
        @ToolParam(name = "checkOut", description = "Check-out date yyyy-MM-dd", required = false)
        String checkOut) {
        if (hotelId == null || hotelId.isBlank()) {
            return failure("missing hotelId");
        }
        Optional<Hotel> found = inventory.findById(hotelId);
        if (found.isEmpty()) {
            return failure("hotel not found: " + hotelId);
        }
        Hotel h = found.get();

        List<Map<String, Object>> rooms = new ArrayList<>();
        if (h.rooms() != null) {
            for (Room r : h.rooms()) {
                Map<String, Object> rm = new LinkedHashMap<>();
                rm.put("roomId", r.roomId());
                rm.put("roomName", r.roomName());
                rm.put("bedTypeName", r.bedTypeName());
                rm.put("area", r.area());
                rm.put("window", r.window());
                rm.put("breakfastIncluded", r.isBreakfastIncluded());
                rm.put("cancellable", r.isCancellable());
                rm.put("rmbPrice", r.rmbPrice());
                rooms.add(rm);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("hotelId", h.hotelId());
        out.put("chineseName", h.chineseName());
        out.put("star", h.star());
        out.put("brand", h.brand());
        out.put("lowestPrice", h.lowestPrice());
        out.put("commentScore", h.commentScore());
        out.put("district", h.district());
        out.put("address", h.address());
        out.put("facilityTags", h.facilityTags());
        out.put("checkIn", checkIn);
        out.put("checkOut", checkOut);
        out.put("rooms", rooms);
        return out;
    }

    /**
     * Books a specific room in a specific hotel. This is a fake write (returns a canned
     * confirmation string) so the demo has no external dependency, but it is registered with
     * an {@code addAskRule} in the agent definition — AgentScope raises
     * {@code RequireUserConfirmEvent} before invocation, which the openJiuwen AgentScope
     * adapter surfaces to callers as {@code TYPE_INTERRUPT kind=confirmation} across A2A.
     *
     * <p>The tool body only executes after the caller resumes with {@code APPROVE}; on
     * {@code REJECT} AgentScope short-circuits and this method is never entered.
     *
     * @param hotelId   hotel identifier from hotel_search / hotel_detail
     * @param roomId    room identifier from hotel_detail
     * @param checkIn   check-in date yyyy-MM-dd
     * @param checkOut  check-out date yyyy-MM-dd
     * @param guestName guest full name
     * @return fake booking confirmation summary
     */
    @Tool(name = "book_hotel",
        description = "Book a specific room in a specific hotel for the given date range. "
            + "MUST be called only after the user has confirmed the intent; the underlying "
            + "permission rule surfaces a confirmation interrupt before the booking actually "
            + "commits.")
    public Map<String, Object> bookHotel(
        @ToolParam(name = "hotelId", description = "Hotel identifier")
        String hotelId,
        @ToolParam(name = "roomId", description = "Room identifier")
        String roomId,
        @ToolParam(name = "checkIn", description = "Check-in date yyyy-MM-dd")
        String checkIn,
        @ToolParam(name = "checkOut", description = "Check-out date yyyy-MM-dd")
        String checkOut,
        @ToolParam(name = "guestName", description = "Guest full name")
        String guestName) {
        Optional<Hotel> hotel = inventory.findById(hotelId);
        if (hotel.isEmpty()) {
            return failure("hotel not found: " + hotelId);
        }
        Room room = hotel.get().rooms() == null ? null : hotel.get().rooms().stream()
            .filter(r -> Objects.equals(r.roomId(), roomId))
            .findFirst()
            .orElse(null);
        if (room == null) {
            return failure("room not found: hotelId=" + hotelId + " roomId=" + roomId);
        }

        String orderId = "BK-" + System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("orderId", orderId);
        out.put("hotelId", hotelId);
        out.put("hotelName", hotel.get().chineseName());
        out.put("roomId", roomId);
        out.put("roomName", room.roomName());
        out.put("checkIn", checkIn);
        out.put("checkOut", checkOut);
        out.put("guestName", guestName);
        out.put("totalPrice", room.rmbPrice());
        out.put("summary", "已为 " + guestName + " 预订 " + hotel.get().chineseName()
            + " · " + room.roomName() + "，订单号 " + orderId);
        return out;
    }

    // ─── helpers ──────────────────────────────────────

    private static Map<String, Object> summarize(Hotel h, boolean isPolicyOk) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("hotelId", h.hotelId());
        row.put("chineseName", h.chineseName());
        row.put("star", h.star());
        row.put("brand", h.brand());
        row.put("lowestPrice", h.lowestPrice());
        row.put("commentScore", h.commentScore());
        row.put("district", h.district());
        row.put("policyOk", isPolicyOk);
        return row;
    }

    private static boolean matchesKeywords(Hotel h, List<String> keywords) {
        if (keywords.isEmpty()) {
            return true;
        }
        // Haystack 含 district + address + facilityTags + chineseName + brand:
        // mock 数据里 district 通常只写商圈(如"陆家嘴"),而 address 里含"XX区"(如"浦东新区..."),
        // 所以必须把 address 也纳入,才能让 keyword="浦东"/"海淀"/"朝阳" 匹配到区县层面。
        // chineseName + brand 也纳入,让 keyword="示例品牌A"/"示例品牌B"/"北京站" 之类也能匹配。
        String haystack = (
                (h.district() == null ? "" : h.district()) + " "
                + (h.address() == null ? "" : h.address()) + " "
                + (h.chineseName() == null ? "" : h.chineseName()) + " "
                + (h.brand() == null ? "" : h.brand()) + " "
                + String.join(" ", h.facilityTags() == null ? List.of() : h.facilityTags())
            ).toLowerCase(Locale.ROOT);
        for (String kw : keywords) {
            if (haystack.contains(kw.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static List<String> splitCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : csv.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static Map<String, Object> failure(String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("error", message);
        return out;
    }
}
