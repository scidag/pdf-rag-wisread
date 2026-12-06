package com.wisread.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;

/**
 * 租户覆盖配置响应项（PC 端配置中心列表用）。
 */
public record TenantConfigResponse(
        String configKey,
        JsonNode configValue,
        Long version,
        Instant updatedAt
) {
}
