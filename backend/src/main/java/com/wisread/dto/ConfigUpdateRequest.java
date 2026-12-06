package com.wisread.dto;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.NotNull;

/**
 * 配置写入请求体。
 * value 为任意 JSON 值（数字 / 布尔 / 字符串 / 对象 / 数组），
 * 服务层按配置键注册表的 valueType 校验类型；reason 为可选变更原因。
 */
public record ConfigUpdateRequest(
        @NotNull(message = "配置值不能为空")
        JsonNode value,
        String reason
) {
}
