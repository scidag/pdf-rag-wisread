package com.wisread.dto;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 配置写入响应：返回存储后的规范化值与版本号。
 */
public record ConfigUpdateResponse(
        String configKey,
        JsonNode configValue,
        Long version
) {
}
