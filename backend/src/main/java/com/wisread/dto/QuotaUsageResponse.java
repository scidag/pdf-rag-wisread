package com.wisread.dto;

import java.time.Instant;

/**
 * 配额自查单项响应（SaaS 阶段二，需求文档 10.5，PC 端用量页）。
 *
 * @param quotaKey  配额键（九个键之一）
 * @param used      当前用量（STOCK=实时水位 / MONTHLY=当月累计）
 * @param limit     生效上限（Workspace 级定义优先 → Tenant 总级定义 → 内置默认）
 * @param period    周期：STOCK / MONTHLY
 * @param resetTime 月度重置时间（下月 1 号 0 点）；STOCK 为 null
 */
public record QuotaUsageResponse(
        String quotaKey,
        long used,
        long limit,
        String period,
        Instant resetTime
) {
}
