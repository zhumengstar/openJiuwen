/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SmartNetSearchClient 单测（不走 HTTP/Spring：直接 new + 反射注字段，@Value 字段初始值
 * 已对齐 yml 默认，见 {@link SmartNetSearchClient}）。
 *
 * <p>覆盖：请求模板占位符替换 / searchId 自动 UUID / question JSON 转义 / 响应解析
 * （成功拼素材、code!=0 空串、空结果空串、摘要回落正文）/ 可用性判定（凭证+启用）。
 */
class SmartNetSearchClientTest {
    private static final ObjectMapper M = new ObjectMapper();

    private static SmartNetSearchClient client() {
        return new SmartNetSearchClient();
    }

    private static void set(Object o, String name, Object value) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        Class<?> t = f.getType();
        if (t == int.class) {
            f.setInt(o, value instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(value)));
        } else if (t == boolean.class) {
            f.setBoolean(o, value instanceof Boolean isBool ? isBool : Boolean.parseBoolean(String.valueOf(value)));
        } else {
            f.set(o, value);
        }
    }

    @Test
    void buildBody_templatePlaceholderReplaced_allFields() throws Exception {
        SmartNetSearchClient c = client();
        set(c, "requestTemplate", "{\"searchId\":{{searchId}},\"appId\":{{appId}},\"question\":{{question}},"
                + "\"history\":{{history}},\"topN\":{{topN}},\"ifExpansion\":{{ifExpansion}},"
                + "\"ifRerank\":{{ifRerank}},\"ifSearchInternet\":{{ifSearchInternet}}}");
        set(c, "appId", "2");
        set(c, "searchId", "11111");
        set(c, "count", 3);
        set(c, "isExpansion", true);
        set(c, "isRerank", false);
        set(c, "isSearchInternet", true);

        String body = c.buildBody("哪一年成立的呢");
        JsonNode b = M.readTree(body);

        assertEquals("11111", b.path("searchId").asText());
        assertEquals("2", b.path("appId").asText());
        assertEquals("哪一年成立的呢", b.path("question").asText());
        assertEquals(0, b.path("history").size());
        assertEquals(3, b.path("topN").asInt());
        assertEquals(true, b.path("ifExpansion").asBoolean());
        assertEquals(false, b.path("ifRerank").asBoolean());
        assertEquals(true, b.path("ifSearchInternet").asBoolean());
    }

    @Test
    void buildBody_emptySearchIdAutoUuid_questionEscaped() throws Exception {
        SmartNetSearchClient c = client();
        set(c, "requestTemplate", "{\"searchId\":{{searchId}},\"question\":{{question}}}");
        set(c, "appId", "2");
        set(c, "searchId", "");

        String body1 = c.buildBody("他说\"好\"吗");
        String body2 = c.buildBody("再查一次");
        JsonNode j1 = M.readTree(body1);
        JsonNode j2 = M.readTree(body2);

        // searchId 空 → 每请求自动 UUID（36 位），两次不重复
        assertEquals(36, j1.path("searchId").asText().length());
        assertNotEquals(j1.path("searchId").asText(), j2.path("searchId").asText());
        // question 含引号 → JSON 转义后还原
        assertEquals("他说\"好\"吗", j1.path("question").asText());
    }

    @Test
    void parseResults_success_titleSummaryUrl() throws Exception {
        SmartNetSearchClient c = client();
        String json = "{\"code\":\"0\",\"msg\":\"success\",\"result\":{\"docs\":["
                + "{\"extract\":null,\"mainText\":\"示例检索结果摘要。\","
                + "\"siteName\":null,\"source\":null,\"title\":\"示例标题A\",\"relevance\":\"0.673828125\","
                + "\"url\":\"http://example.internal:__YOUR_PORT__/demo.html?uuid=CUST_000001\"}]}}";

        String out = c.parseResults(json);

        assertTrue(out.startsWith("标题：示例标题A"));
        assertTrue(out.contains("摘要：示例检索结果摘要"));
        assertTrue(out.contains("链接：http://example.internal:__YOUR_PORT__/demo.html?uuid=CUST_000001"));
    }

    @Test
    void parseResults_codeNonSuccess_returnsEmpty() throws Exception {
        SmartNetSearchClient c = client();
        String json = "{\"code\":\"1\",\"msg\":\"系统繁忙\",\"result\":{\"docs\":[{\"title\":\"t\"}]}}";
        assertEquals("", c.parseResults(json));
    }

    @Test
    void parseResults_emptyOrMissing_returnsEmpty() throws Exception {
        SmartNetSearchClient c = client();
        assertEquals("", c.parseResults("{\"code\":\"0\",\"result\":{\"docs\":[]}}"));
        assertEquals("", c.parseResults("{\"code\":\"0\"}"));
    }

    @Test
    void parseResults_summaryMissingFallsBackToTextTruncated() throws Exception {
        SmartNetSearchClient c = client();
        set(c, "maxSummaryChars", 10);
        String json = "{\"code\":\"0\",\"result\":{\"docs\":[{\"extract\":null,"
                + "\"mainText\":\"一二三四五六七八九十甲乙丙丁\",\"title\":\"t\",\"url\":\"u\"}]}}";

        String out = c.parseResults(json);

        assertTrue(out.contains("摘要：一二三四五六七八九十")); // 截断到 10 字
    }

    @Test
    void hasCredential_endpointAppIdTemplateAllPresent() throws Exception {
        SmartNetSearchClient c = client();
        assertFalse(c.hasCredential());                       // 全空不可用
        set(c, "baseUrl", "http://example.internal:__YOUR_PORT__");
        assertFalse(c.hasCredential());                       // 缺 appId
        set(c, "appId", "2");
        assertFalse(c.hasCredential());                       // 缺模板
        set(c, "requestTemplate", "{}");
        assertTrue(c.hasCredential());
        assertTrue(c.isConfigured());                         // isConfigured 走 hasCredential
    }

    @Test
    void authHeader_noKeyOmitted_keySendsBearer() throws Exception {
        SmartNetSearchClient c = client();
        assertTrue(c.authHeader().isEmpty());
        set(c, "apiKey", "__YOUR_API_KEY__");
        assertEquals("Bearer __YOUR_API_KEY__", c.authHeader().orElseThrow());
    }

    @Test
    void providerNameAndEnabledDimension() throws Exception {
        SmartNetSearchClient c = client();
        assertEquals("smartnet", c.providerName());
        assertTrue(c.isEnabled());                            // 字段初始值对齐 yml 默认
        set(c, "isEnabled", false);
        assertFalse(c.isEnabled());
    }

    // ── 站点白名单事前定向（{{domains}} 槽位，2026-10-19 预埋）──

    @Test
    void buildBody_templateHasDomainsPlaceholder_replacedWithJsonArray() throws Exception {
        SmartNetSearchClient c = client();
        set(c, "requestTemplate", "{\"appId\":{{appId}},\"question\":{{question}},\"domains\":{{domains}}}");
        set(c, "appId", "2");

        String body = c.buildBody("招标公告", List.of("procurement.example.com", "bank.example.com"));
        JsonNode b = M.readTree(body);

        assertEquals("招标公告", b.path("question").asText());
        assertTrue(b.path("domains").isArray());
        assertEquals(2, b.path("domains").size());
        assertEquals("procurement.example.com", b.path("domains").get(0).asText());
        assertEquals("bank.example.com", b.path("domains").get(1).asText());
    }

    @Test
    void buildBody_templateWithoutDomainsPlaceholder_identicalToSingleArg() throws Exception {
        SmartNetSearchClient c = client();
        set(c, "requestTemplate", "{\"appId\":{{appId}},\"question\":{{question}}}");
        set(c, "appId", "2");

        String one = c.buildBody("招标公告");
        String two = c.buildBody("招标公告", List.of("procurement.example.com"));

        // 未预埋占位符 → domains 被丢弃，零行为变化（不支持站点参数的源回落事后过滤兜底）
        assertEquals(one, two);
        assertTrue(M.readTree(two).path("domains").isMissingNode());
    }

    @Test
    void buildBody_domainsEmptyOrNull_replacedWithEmptyArray() throws Exception {
        SmartNetSearchClient c = client();
        set(c, "requestTemplate", "{\"appId\":{{appId}},\"domains\":{{domains}}}");
        set(c, "appId", "2");

        assertEquals(0, M.readTree(c.buildBody("q", List.of())).path("domains").size());
        assertEquals(0, M.readTree(c.buildBody("q", null)).path("domains").size());
    }

    @Test
    void buildBody_domainQuotesBackslash_jsonEscapedRoundTrip() throws Exception {
        SmartNetSearchClient c = client();
        set(c, "requestTemplate", "{\"appId\":{{appId}},\"domains\":{{domains}}}");
        set(c, "appId", "2");

        String body = c.buildBody("q", List.of("a\"b.com", "c\\d.com"));
        JsonNode domains = M.readTree(body).path("domains");

        assertEquals("a\"b.com", domains.get(0).asText());
        assertEquals("c\\d.com", domains.get(1).asText());
    }

    @Test
    void supportsDomains_placeholderPresenceDecides() throws Exception {
        SmartNetSearchClient c = client();
        assertFalse(c.supportsDomains());                     // 默认模板未预埋 → 不支持（不下发哑弹）
        set(c, "requestTemplate", "{\"question\":{{question}}}");
        assertFalse(c.supportsDomains());
        set(c, "requestTemplate", "{\"question\":{{question}},\"domains\":{{domains}}}");
        assertTrue(c.supportsDomains());                      // 预埋即声明支持
    }
}
