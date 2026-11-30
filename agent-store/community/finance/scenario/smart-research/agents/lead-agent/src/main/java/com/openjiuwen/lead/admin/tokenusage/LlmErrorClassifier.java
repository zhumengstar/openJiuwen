/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.tokenusage;

import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Optional;

/**
 * LLM 上游调用异常分类器 — 把 RestTemplate 抛的异常归一为 error_type 字符串，落 token_usage.error_type。
 * 
 * <p>RestTemplate 标准行为（SimpleClientHttpRequestFactory）：
 * <ul>
 *   <li>上游 4xx（含 429 限流）→ {@link HttpClientErrorException}，{@code getStatusCode()} 取具体码</li>
 *   <li>上游 5xx → {@link HttpServerErrorException}</li>
 *   <li>连接超时/读超时/连接拒绝/DNS 失败 → {@link ResourceAccessException}，cause 区分</li>
 * </ul>
 * 
 * <p>分类值：429 / 5xx / timeout / connection / client_4xx / other。
 * 429 单独拎出便于"限流"专项统计（上游限流是最高频故障）。
 * 
 * <p>LlmProxyController（/api/llm/chat 代理）与 LlmClient（意图识别）catch 块共用。
 *
 * @since v1.0.0
 */
public final class LlmErrorClassifier {
    private LlmErrorClassifier() {}

    /**
     * 把 LLM 调用异常归一为 error_type。
     *
     * @param e RestTemplate 调用抛的异常（或任意异常，归 other）
     * @return 429/5xx/timeout/connection/client_4xx/other
     */
    public static String classify(Exception e) {
        if (e == null) {
            return "other";
        }
        if (e instanceof HttpClientErrorException h) {
            return h.getStatusCode().value() == 429 ? "429" : "client_4xx";
        }
        if (e instanceof HttpServerErrorException) {
            return "5xx";
        }
        if (e instanceof ResourceAccessException r) {
            Throwable c = r.getCause();
            if (c instanceof SocketTimeoutException) {
                return "timeout";
            }
            if (c instanceof ConnectException || c instanceof UnknownHostException) {
                return "connection";
            }
            return "other";
        }
        return "other";
    }

    /**
     * 截断错误消息到 maxLen 字符，防 errorMessage 列（VARCHAR 500）溢出。null 安全。 
     *
     * @param msg 消息。
     * @param maxLen 最大值长度。
     * @return 返回截断的结果。
     */
    public static Optional<String> truncate(String msg, int maxLen) {
        if (msg == null) {
            return Optional.empty();
        }
        return Optional.of(msg.length() <= maxLen ? msg : msg.substring(0, maxLen));
    }
}
