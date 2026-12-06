package com.wisread.exception;

import java.time.Instant;

/**
 * 配额超限统一响应体（Record，需求文档 10.5）。
 * 结构化错误码 + 超限维度 + 已用量 + 上限 + 提示消息 + 恢复/重置时间。
 * 示例：
 * {@code {"code":"QUOTA_EXCEEDED","quotaKey":"embedding_tokens","used":950000,"limit":1000000,"message":"Embedding Token 配额不足","resetTime":null}}
 */
public record QuotaExceededResponse(
        String code,
        String quotaKey,
        long used,
        long limit,
        String message,
        Instant resetTime
) {
    /** 固定错误码：配额超限。 */
    public static final String CODE_QUOTA_EXCEEDED = "QUOTA_EXCEEDED";
}
