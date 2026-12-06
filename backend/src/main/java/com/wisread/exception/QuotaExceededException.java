package com.wisread.exception;

import org.springframework.http.HttpStatus;

import java.time.Instant;

/**
 * 配额超限异常（SaaS 阶段二，需求文档 10.5）。
 * 预检发现任一层级（Workspace 级 / Tenant 总级）配额不足时抛出，
 * 由 {@link GlobalExceptionHandler} 映射为 HTTP 429 并返回结构化错误体
 * {@link QuotaExceededResponse}（携带超限维度、已用量、上限与重置时间）。
 */
public class QuotaExceededException extends ApiException {

    private final String quotaKey; // 超限的配额键
    private final long used; // 已使用量
    private final long limit; // 配额上限
    private final String period; // 周期：STOCK / MONTHLY
    private final Instant resetTime; // MONTHLY = 下月 1 号 0 点；STOCK = null

    /**
     * 构造配额超限异常。
     *
     * @param quotaKey  超限的配额键
     * @param used      已使用量
     * @param limit     配额上限
     * @param period    周期：STOCK / MONTHLY
     * @param resetTime 重置/恢复时间；STOCK 为 null
     * @param message   错误描述
     */
    public QuotaExceededException(String quotaKey, long used, long limit, String period, Instant resetTime, String message) {
        super(HttpStatus.TOO_MANY_REQUESTS, message);
        this.quotaKey = quotaKey;
        this.used = used;
        this.limit = limit;
        this.period = period;
        this.resetTime = resetTime;
    }

    public String getQuotaKey() {
        return quotaKey;
    }

    public long getUsed() {
        return used;
    }

    public long getLimit() {
        return limit;
    }

    public String getPeriod() {
        return period;
    }

    public Instant getResetTime() {
        return resetTime;
    }
}
