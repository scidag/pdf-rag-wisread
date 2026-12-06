package com.wisread.internal;

import com.wisread.entity.EmbeddingRebuildJob;
import com.wisread.exception.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 内部服务接口控制器（需求文档 14.4，SaaS 阶段二）。
 *
 * <p>安全模型：服务间认证使用共享令牌——调用方（租户端 tenant-admin）携带
 * {@code X-Internal-Token} 请求头，与配置 {@code wisread.internal-api.token}
 * （生产经环境变量注入）常数时间比对。令牌未配置（默认空）时所有内部接口一律 401，
 * 即默认禁用；部署上 /internal/** 不应对公网暴露（网关屏蔽），本令牌为第二道防线。
 *
 * <p>每次调用记录来源（X-Internal-Source 请求头，缺省 tenant-admin）供审计。
 */
@RestController
@RequestMapping("/internal")
public class InternalApiController {

    private static final Logger log = LoggerFactory.getLogger(InternalApiController.class);

    private final InternalApiService internalApiService;
    private final String internalToken;

    public InternalApiController(InternalApiService internalApiService,
                                 @Value("${wisread.internal-api.token:}") String internalToken) {
        this.internalApiService = internalApiService;
        this.internalToken = internalToken == null ? "" : internalToken;
    }

    /** POST /internal/documents/{id}/retry：项目链文档重试（params: tenantId, userId）。 */
    @PostMapping("/documents/{id}/retry")
    public ResponseEntity<Map<String, Object>> retryDocument(
            @PathVariable Long id,
            @RequestParam Long tenantId,
            @RequestParam Long userId,
            HttpServletRequest request) {
        requireToken(request);
        return ResponseEntity.ok(internalApiService.retryDocument(tenantId, userId, id));
    }

    /** POST /internal/knowledge-bases/{id}/reindex：知识库重索引（params: tenantId, userId）。 */
    @PostMapping("/knowledge-bases/{id}/reindex")
    public ResponseEntity<Map<String, Object>> reindexKnowledgeBase(
            @PathVariable Long id,
            @RequestParam Long tenantId,
            @RequestParam Long userId,
            HttpServletRequest request) {
        requireToken(request);
        return ResponseEntity.ok(internalApiService.reindexKnowledgeBase(tenantId, userId, id));
    }

    /** POST /internal/knowledge-bases/{id}/delete-cascade：KB 删除级联清理（chunks/向量/MinIO）。 */
    @PostMapping("/knowledge-bases/{id}/delete-cascade")
    public ResponseEntity<Map<String, Object>> deleteKnowledgeBaseCascade(
            @PathVariable Long id,
            @RequestParam Long tenantId,
            @RequestParam Long userId,
            HttpServletRequest request) {
        requireToken(request);
        return ResponseEntity.ok(internalApiService.deleteKnowledgeBaseCascade(tenantId, userId, id));
    }

    /** POST /internal/projects/{id}/documents/reparse-batch：A5 变更后项目批量重解析。 */
    @PostMapping("/projects/{id}/documents/reparse-batch")
    public ResponseEntity<Map<String, Object>> reparseProjectDocumentsBatch(
            @PathVariable Long id,
            @RequestParam Long tenantId,
            @RequestParam Long userId,
            HttpServletRequest request) {
        requireToken(request);
        return ResponseEntity.ok(internalApiService.reparseProjectDocumentsBatch(tenantId, userId, id));
    }

    /** POST /internal/knowledge-bases/{id}/embedding-switch：A13 影子重建任务创建，body {model, reason}。 */
    @PostMapping("/knowledge-bases/{id}/embedding-switch")
    public ResponseEntity<Map<String, Object>> createEmbeddingSwitch(
            @PathVariable Long id,
            @RequestParam Long tenantId,
            @RequestParam Long userId,
            @RequestBody(required = false) Map<String, String> body,
            HttpServletRequest request) {
        requireToken(request);
        EmbeddingRebuildJob job = internalApiService.createEmbeddingSwitch(
                tenantId, userId, id,
                body != null ? body.get("model") : null,
                body != null ? body.get("reason") : null);
        return ResponseEntity.ok(Map.of(
                "taskId", job.getId(),
                "status", job.getStatus(),
                "targetModel", job.getTargetModel(),
                "scopeProjectChunks", job.getScopeProjectChunks(),
                "scopeKbChunks", job.getScopeKbChunks()));
    }

    /** GET /internal/tasks/{taskId}：重建任务进度查询。 */
    @GetMapping("/tasks/{taskId}")
    public ResponseEntity<Map<String, Object>> getTask(
            @PathVariable Long taskId,
            HttpServletRequest request) {
        requireToken(request);
        EmbeddingRebuildJob job = internalApiService.getTask(taskId);
        return ResponseEntity.ok(Map.of(
                "taskId", job.getId(),
                "type", "EMBEDDING_REBUILD",
                "status", job.getStatus(),
                "targetModel", job.getTargetModel(),
                "scopeProjectChunks", job.getScopeProjectChunks(),
                "scopeKbChunks", job.getScopeKbChunks(),
                "rebuiltProjectChunks", job.getRebuiltProjectChunks(),
                "rebuiltKbChunks", job.getRebuiltKbChunks(),
                "errorMessage", job.getErrorMessage() == null ? "" : job.getErrorMessage()));
    }

    /**
     * 服务间认证：X-Internal-Token 常数时间比对；令牌未配置时一律拒绝（默认禁用）。
     * 每次校验（含失败）记录来源与路径，供审计与告警。
     */
    private void requireToken(HttpServletRequest request) {
        String source = request.getHeader("X-Internal-Source");
        String sourceName = source == null || source.isBlank() ? "tenant-admin" : source;
        if (internalToken.isBlank()) {
            log.warn("内部接口被拒：服务间令牌未配置 path={} source={}", request.getRequestURI(), sourceName);
            throw new ApiException(HttpStatus.UNAUTHORIZED, "internal api disabled");
        }
        String provided = request.getHeader("X-Internal-Token");
        if (provided == null || !constantTimeEquals(internalToken, provided)) {
            log.warn("内部接口被拒：令牌校验失败 path={} source={} remote={}",
                    request.getRequestURI(), sourceName, request.getRemoteAddr());
            throw new ApiException(HttpStatus.UNAUTHORIZED, "invalid internal token");
        }
    }

    /** 常数时间字符串比较，避免计时侧信道。 */
    private boolean constantTimeEquals(String expected, String provided) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }
}
