package com.wisread.controller;

import com.wisread.entity.EmbeddingRebuildJob;
import com.wisread.entity.WorkspaceMember;
import com.wisread.exception.ApiException;
import com.wisread.modelregistry.EmbeddingModelAdminService;
import com.wisread.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;

/**
 * A13 Embedding 模型切换控制器（需求文档 5.14，SaaS 阶段二）。
 *
 * <p>端点（基础路径 /api/v1/models/embedding）：
 * <ul>
 *   <li>GET /：平台 Embedding 白名单 + 当前生效模型 + 预计重建范围（OWNER/MEMBER 可读）；</li>
 *   <li>POST /switch：发起切换（兼容性校验 + 影子重建任务），仅 OWNER；</li>
 *   <li>GET /rebuild/status：最近一次重建任务状态，仅 OWNER；</li>
 *   <li>POST /rebuild/cancel：取消重建任务，仅 OWNER。</li>
 * </ul>
 * 越权统一 404（v3.1 策略，不泄露资源存在性）。
 */
@RestController
@RequestMapping("/api/v1/models/embedding")
public class EmbeddingModelController {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingModelController.class);

    private final EmbeddingModelAdminService embeddingModelAdminService;

    public EmbeddingModelController(EmbeddingModelAdminService embeddingModelAdminService) {
        this.embeddingModelAdminService = embeddingModelAdminService;
    }

    /** GET /api/v1/models/embedding：白名单 + 当前生效模型 + 预计重建范围。 */
    @GetMapping
    public ResponseEntity<EmbeddingModelAdminService.EmbeddingModelList> listModels() {
        TenantContext.WorkspaceContext context = TenantContext.require();
        return ResponseEntity.ok(embeddingModelAdminService.listModels(context.tenantId()));
    }

    /** POST /api/v1/models/embedding/switch：发起切换（仅 OWNER），入参 {model, reason}。 */
    @PostMapping("/switch")
    public ResponseEntity<Map<String, Object>> switchModel(@RequestBody Map<String, String> request) {
        TenantContext.WorkspaceContext context = requireOwner();
        String targetModel = request.get("model");
        EmbeddingRebuildJob job = embeddingModelAdminService.switchModel(
                context.tenantId(), context.workspaceId(), context.userId(),
                targetModel, request.get("reason"));
        log.info("A13 模型切换写操作完成 jobId={} tenantId={} workspaceId={} userId={} targetModel={}",
                job.getId(), context.tenantId(), context.workspaceId(), context.userId(), targetModel);
        return ResponseEntity.ok(toJobResponse(job));
    }

    /** GET /api/v1/models/embedding/rebuild/status：最近一次重建任务状态（仅 OWNER）。 */
    @GetMapping("/rebuild/status")
    public ResponseEntity<Map<String, Object>> rebuildStatus() {
        TenantContext.WorkspaceContext context = requireOwner();
        EmbeddingRebuildJob job = embeddingModelAdminService.getLatestJob(context.tenantId());
        if (job == null) {
            return ResponseEntity.ok(Map.of("status", "NONE"));
        }
        return ResponseEntity.ok(toJobResponse(job));
    }

    /** POST /api/v1/models/embedding/rebuild/cancel：取消重建任务（仅 OWNER）。 */
    @PostMapping("/rebuild/cancel")
    public ResponseEntity<Map<String, Object>> cancelRebuild() {
        TenantContext.WorkspaceContext context = requireOwner();
        EmbeddingRebuildJob job = embeddingModelAdminService.cancel(context.tenantId(), context.userId());
        log.info("A13 重建任务取消操作完成 jobId={} tenantId={} userId={}",
                job.getId(), context.tenantId(), context.userId());
        return ResponseEntity.ok(toJobResponse(job));
    }

    /** OWNER 校验：非 OWNER 统一 404（v3.1 越权策略）。 */
    private TenantContext.WorkspaceContext requireOwner() {
        TenantContext.WorkspaceContext context = TenantContext.require();
        if (!WorkspaceMember.ROLE_OWNER.equals(context.memberRole())) {
            log.info("A13 模型切换操作越权拦截 userId={} workspaceId={} role={}",
                    context.userId(), context.workspaceId(), context.memberRole());
            throw new ApiException(HttpStatus.NOT_FOUND, "resource not found");
        }
        return context;
    }

    /** 任务快照序列化（进度字段平铺，前端轮询展示用）。 */
    private Map<String, Object> toJobResponse(EmbeddingRebuildJob job) {
        return Map.ofEntries(
                Map.entry("jobId", job.getId()),
                Map.entry("status", job.getStatus()),
                Map.entry("oldModel", job.getOldModel()),
                Map.entry("targetModel", job.getTargetModel()),
                Map.entry("targetDimensions", job.getTargetDimensions()),
                Map.entry("scopeProjectChunks", job.getScopeProjectChunks()),
                Map.entry("scopeKbChunks", job.getScopeKbChunks()),
                Map.entry("rebuiltProjectChunks", job.getRebuiltProjectChunks()),
                Map.entry("rebuiltKbChunks", job.getRebuiltKbChunks()),
                Map.entry("errorMessage", job.getErrorMessage() == null ? "" : job.getErrorMessage()),
                Map.entry("startedAt", job.getStartedAt() == null ? "" : job.getStartedAt().toString()),
                Map.entry("switchAt", job.getSwitchAt() == null ? "" : job.getSwitchAt().toString()),
                Map.entry("completedAt", job.getCompletedAt() == null ? "" : job.getCompletedAt().toString()),
                Map.entry("updatedAt", job.getUpdatedAt() == null
                        ? Instant.now().toString() : job.getUpdatedAt().toString()));
    }
}
