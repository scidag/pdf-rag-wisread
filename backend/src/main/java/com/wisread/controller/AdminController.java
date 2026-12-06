package com.wisread.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.wisread.configcenter.service.ConfigAdminService;
import com.wisread.dto.ConfigUpdateRequest;
import com.wisread.entity.PlatformConfig;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;

/**
 * 管理员（Admin）控制器。
 * 负责面向系统管理员的 REST 端点：连通性探测、平台级配置写入。
 * 该类下的所有接口仅允许 ADMIN 角色访问（由 SecurityConfig 中的 hasRole("ADMIN") 控制）。
 * 基础路径：/api/v1/admin
 */
@RestController
@RequestMapping("/api/v1/admin")
public class AdminController {

    private static final Logger log = LoggerFactory.getLogger(AdminController.class);

    private final ConfigAdminService configAdminService;
    private final ObjectMapper objectMapper;

    public AdminController(ConfigAdminService configAdminService, ObjectMapper objectMapper) {
        this.configAdminService = configAdminService;
        this.objectMapper = objectMapper;
    }

    /** GET /api/v1/admin/ping：管理员连通性探测接口（仅 ADMIN 角色可访问，由 SecurityConfig 的 hasRole("ADMIN") 控制）。
     * 入参：无。
     * 业务含义：返回服务是否正常以及当前服务器时间，用于健康检查 / 探活。
     * 返回：包含 status=ok 与 time（当前时间戳）的 JSON 对象。 */
    @GetMapping("/ping")
    public ResponseEntity<Map<String, Object>> ping() {
        return ResponseEntity.ok(Map.of(
                "status", "ok",
                "time", Instant.now().toString()
        ));
    }

    /** PUT /api/v1/admin/configs/{key}：平台级配置写入（仅 ADMIN 角色）。
     * 入参：路径变量 key（配置键），@Valid ConfigUpdateRequest（JSON 值与可选变更原因）。
     * 业务含义：更新 platform_config.config_value，超出平台护栏直接拒绝（400），
     * 写审计日志（敏感键脱敏）并广播失效。
     * TODO(阶段二后续)：平台端鉴权暂复用 SecurityConfig 的 hasRole("ADMIN")，
     * 独立平台运营后台上线后需迁移为平台管理员认证体系。 */
    @PutMapping("/configs/{key}")
    public ResponseEntity<Map<String, Object>> updatePlatformConfig(
            @PathVariable String key,
            @Valid @RequestBody ConfigUpdateRequest request,
            Authentication authentication) {
        Long operatorId = (Long) authentication.getPrincipal();
        PlatformConfig row = configAdminService.updatePlatformConfig(key, request.value(), operatorId, request.reason());
        log.info("平台配置写操作完成 key={} userId={} version={}", key, operatorId, row.getVersion());
        return ResponseEntity.ok(Map.of(
                "configKey", key,
                "configValue", parse(row.getConfigValue()),
                "version", row.getVersion()
        ));
    }

    private JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return NullNode.getInstance();
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception e) {
            log.warn("平台配置响应值 JSON 解析失败", e);
            return NullNode.getInstance();
        }
    }
}
