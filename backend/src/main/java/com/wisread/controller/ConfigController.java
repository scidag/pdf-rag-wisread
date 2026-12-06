package com.wisread.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wisread.configcenter.service.ConfigAdminService;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.dto.ConfigUpdateRequest;
import com.wisread.dto.ConfigUpdateResponse;
import com.wisread.dto.TenantConfigResponse;
import com.wisread.entity.ResourceConfig;
import com.wisread.entity.TenantConfig;
import com.wisread.entity.WorkspaceMember;
import com.wisread.exception.ApiException;
import com.wisread.tenant.TenantContext;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * PC 端配置中心控制器（SaaS 阶段二）。
 * 提供 19 项有效配置读取与租户/资源级覆盖写入：
 * <ul>
 *   <li>GET /api/v1/configs/effective：当前 Workspace 下有效配置全量（OWNER/MEMBER 均可读，
 *       Prompt 类返回明文供展示）；</li>
 *   <li>GET /api/v1/tenant/configs：当前租户覆盖配置列表；</li>
 *   <li>PUT /api/v1/tenant/configs/{key}：租户级覆盖，仅 OWNER；</li>
 *   <li>PUT /api/v1/projects/{projectId}/configs/{key}：项目级覆盖，仅 OWNER；</li>
 *   <li>PUT /api/v1/kb/{kbId}/configs/{key}：知识库级覆盖，仅 OWNER。</li>
 * </ul>
 * 越权统一 404（v3.1 策略，不泄露资源存在性）。
 */
@RestController
@RequestMapping("/api/v1")
public class ConfigController {

    private static final Logger log = LoggerFactory.getLogger(ConfigController.class);

    private final ConfigService configService;
    private final ConfigAdminService configAdminService;
    private final ObjectMapper objectMapper;

    public ConfigController(ConfigService configService, ConfigAdminService configAdminService,
                            ObjectMapper objectMapper) {
        this.configService = configService;
        this.configAdminService = configAdminService;
        this.objectMapper = objectMapper;
    }

    /** GET /api/v1/configs/effective?resourceType=KB|PROJECT&resourceId=：19 项有效配置（分层合并 + 护栏钳制）。 */
    @GetMapping("/configs/effective")
    public ResponseEntity<Map<String, JsonNode>> effective(
            @RequestParam(required = false) String resourceType,
            @RequestParam(required = false) Long resourceId) {
        TenantContext.WorkspaceContext context = TenantContext.require();
        if (resourceType != null && resourceId == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "resourceType 与 resourceId 必须成对出现");
        }
        Map<String, JsonNode> effective = configService.getAllEffective(
                context.tenantId(), context.workspaceId(), resourceType, resourceId);
        log.debug("有效配置查询完成 tenantId={} workspaceId={} resourceType={} resourceId={} userId={}",
                context.tenantId(), context.workspaceId(), resourceType, resourceId, context.userId());
        return ResponseEntity.ok(effective);
    }

    /** GET /api/v1/tenant/configs：当前租户覆盖配置列表。 */
    @GetMapping("/tenant/configs")
    public ResponseEntity<List<TenantConfigResponse>> listTenantConfigs() {
        TenantContext.WorkspaceContext context = TenantContext.require();
        List<TenantConfigResponse> list = configAdminService.listTenantConfigs(context.tenantId())
                .stream()
                .map(this::toTenantResponse)
                .toList();
        return ResponseEntity.ok(list);
    }

    /** PUT /api/v1/tenant/configs/{key}：租户级覆盖，仅 OWNER 可写。 */
    @PutMapping("/tenant/configs/{key}")
    public ResponseEntity<TenantConfigResponse> updateTenantConfig(
            @PathVariable String key,
            @Valid @RequestBody ConfigUpdateRequest request) {
        TenantContext.WorkspaceContext context = requireOwner();
        TenantConfig row = configAdminService.updateTenantConfig(
                context.tenantId(), key, request.value(), context.userId(), request.reason());
        log.info("租户配置写操作完成 key={} tenantId={} workspaceId={} userId={} version={}",
                key, context.tenantId(), context.workspaceId(), context.userId(), row.getVersion());
        return ResponseEntity.ok(toTenantResponse(row));
    }

    /** PUT /api/v1/projects/{projectId}/configs/{key}：项目级覆盖，仅 OWNER 可写。 */
    @PutMapping("/projects/{projectId}/configs/{key}")
    public ResponseEntity<ConfigUpdateResponse> updateProjectConfig(
            @PathVariable Long projectId,
            @PathVariable String key,
            @Valid @RequestBody ConfigUpdateRequest request) {
        TenantContext.WorkspaceContext context = requireOwner();
        ResourceConfig row = configAdminService.updateResourceConfig(
                context.tenantId(), context.workspaceId(), ResourceConfig.TYPE_PROJECT, projectId,
                key, request.value(), context.userId(), request.reason());
        log.info("项目配置写操作完成 key={} projectId={} tenantId={} workspaceId={} userId={} version={}",
                key, projectId, context.tenantId(), context.workspaceId(), context.userId(), row.getVersion());
        return ResponseEntity.ok(toUpdateResponse(row));
    }

    /** PUT /api/v1/kb/{kbId}/configs/{key}：知识库级覆盖，仅 OWNER 可写。 */
    @PutMapping("/kb/{kbId}/configs/{key}")
    public ResponseEntity<ConfigUpdateResponse> updateKbConfig(
            @PathVariable Long kbId,
            @PathVariable String key,
            @Valid @RequestBody ConfigUpdateRequest request) {
        TenantContext.WorkspaceContext context = requireOwner();
        ResourceConfig row = configAdminService.updateResourceConfig(
                context.tenantId(), context.workspaceId(), ResourceConfig.TYPE_KB, kbId,
                key, request.value(), context.userId(), request.reason());
        log.info("知识库配置写操作完成 key={} kbId={} tenantId={} workspaceId={} userId={} version={}",
                key, kbId, context.tenantId(), context.workspaceId(), context.userId(), row.getVersion());
        return ResponseEntity.ok(toUpdateResponse(row));
    }

    /** OWNER 校验：非 OWNER 统一 404（v3.1 越权策略）。 */
    private TenantContext.WorkspaceContext requireOwner() {
        TenantContext.WorkspaceContext context = TenantContext.require();
        if (!WorkspaceMember.ROLE_OWNER.equals(context.memberRole())) {
            log.info("配置写操作越权拦截 userId={} workspaceId={} role={}",
                    context.userId(), context.workspaceId(), context.memberRole());
            throw new ApiException(HttpStatus.NOT_FOUND, "resource not found");
        }
        return context;
    }

    private TenantConfigResponse toTenantResponse(TenantConfig row) {
        return new TenantConfigResponse(row.getConfigKey(), parse(row.getConfigValue()), row.getVersion(), row.getUpdatedAt());
    }

    private ConfigUpdateResponse toUpdateResponse(ResourceConfig row) {
        return new ConfigUpdateResponse(row.getConfigKey(), parse(row.getConfigValue()), row.getVersion());
    }

    private JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception e) {
            log.warn("配置响应值 JSON 解析失败", e);
            return null;
        }
    }
}
