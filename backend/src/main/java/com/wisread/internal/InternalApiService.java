package com.wisread.internal;

import com.wisread.entity.EmbeddingRebuildJob;
import com.wisread.exception.ApiException;
import com.wisread.modelregistry.EmbeddingModelAdminService;
import com.wisread.repository.EmbeddingRebuildJobRepository;
import com.wisread.service.DocumentProcessingService;
import com.wisread.service.KnowledgeBaseService;
import com.wisread.service.KnowledgeDocumentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 内部服务接口实现（需求文档 14.4，SaaS 阶段二）。
 *
 * <p>供租户端（tenant-admin）经服务间认证调用，执行文档重试、KB 重索引、
 * KB 删除级联清理、批量重解析与 A13 影子重建等强约束状态机操作——
 * 租户端禁止直接写 documents/document_chunks 等业务表（文档 2.2 核心写权规则）。
 *
 * <p>安全约束：
 * <ul>
 *   <li>服务间认证由 Controller 侧 X-Internal-Token 把关（令牌未配置则全部拒绝）；</li>
 *   <li>所有资源先校验 Tenant 归属（tenantId 必传），越权/不存在统一 404；</li>
 *   <li>userId 为代理操作人（Workspace OWNER），后续成员协作阶段由租户端传入实际成员；</li>
 *   <li>每次调用记录来源（source=tenant-admin）与资源 ID，供审计。</li>
 * </ul>
 */
@Service
public class InternalApiService {

    private static final Logger log = LoggerFactory.getLogger(InternalApiService.class);

    private final JdbcTemplate jdbcTemplate;
    private final DocumentProcessingService documentProcessingService;
    private final KnowledgeDocumentService knowledgeDocumentService;
    private final KnowledgeBaseService knowledgeBaseService;
    private final EmbeddingModelAdminService embeddingModelAdminService;
    private final EmbeddingRebuildJobRepository rebuildJobRepository;

    public InternalApiService(JdbcTemplate jdbcTemplate,
                              DocumentProcessingService documentProcessingService,
                              KnowledgeDocumentService knowledgeDocumentService,
                              KnowledgeBaseService knowledgeBaseService,
                              EmbeddingModelAdminService embeddingModelAdminService,
                              EmbeddingRebuildJobRepository rebuildJobRepository) {
        this.jdbcTemplate = jdbcTemplate;
        this.documentProcessingService = documentProcessingService;
        this.knowledgeDocumentService = knowledgeDocumentService;
        this.knowledgeBaseService = knowledgeBaseService;
        this.embeddingModelAdminService = embeddingModelAdminService;
        this.rebuildJobRepository = rebuildJobRepository;
    }

    /**
     * 项目链文档重试：状态复位 UPLOADED + 处理任务复位 PENDING → 重新触发异步流水线。
     * PROCESSING 中的文档拒绝（409），避免与进行中的流水线互相踩踏。
     */
    public Map<String, Object> retryDocument(Long tenantId, Long userId, Long documentId) {
        requireTenantRow("documents", documentId, tenantId);
        String status = queryStatus("documents", documentId);
        if ("PROCESSING".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "文档处理中，请勿重复操作");
        }
        jdbcTemplate.update(
                "UPDATE documents SET status = 'UPLOADED', retry_count = 0, error_message = NULL "
                        + "WHERE id = ? AND tenant_id = ?", documentId, tenantId);
        jdbcTemplate.update(
                "UPDATE document_jobs SET status = 'PENDING', error_message = NULL WHERE document_id = ?",
                documentId);
        documentProcessingService.processDocument(documentId, userId);
        log.info("内部接口：项目文档重试已触发 documentId={} tenantId={} userId={} source=tenant-admin",
                documentId, tenantId, userId);
        return Map.of("documentId", documentId, "status", "RETRIGGERED");
    }

    /**
     * 知识库重索引：逐个重新解析 KB 下全部文档（PROCESSING 中的跳过并 WARN）。
     */
    public Map<String, Object> reindexKnowledgeBase(Long tenantId, Long userId, Long kbId) {
        requireTenantRow("knowledge_bases", kbId, tenantId);
        List<Long> documentIds = jdbcTemplate.queryForList(
                "SELECT id FROM knowledge_documents WHERE knowledge_base_id = ? AND tenant_id = ? "
                        + "AND status <> 'PROCESSING' ORDER BY id",
                Long.class, kbId, tenantId);
        for (Long documentId : documentIds) {
            try {
                knowledgeDocumentService.reparse(userId, documentId);
            } catch (Exception exception) {
                log.warn("内部接口：KB 重索引单文档失败（跳过继续） documentId={} kbId={} tenantId={} reason={}",
                        documentId, kbId, tenantId, exception.getMessage());
            }
        }
        log.info("内部接口：知识库重索引已触发 kbId={} tenantId={} userId={} documents={} source=tenant-admin",
                kbId, tenantId, userId, documentIds.size());
        return Map.of("knowledgeBaseId", kbId, "retriggered", documentIds.size());
    }

    /**
     * KB 删除级联清理（v3.1 补）：逐文档物理删除（向量/切片/MinIO 对象），
     * 再软删除 KB 本体（可恢复，便于误删兜底）。
     */
    public Map<String, Object> deleteKnowledgeBaseCascade(Long tenantId, Long userId, Long kbId) {
        requireTenantRow("knowledge_bases", kbId, tenantId);
        List<Long> documentIds = jdbcTemplate.queryForList(
                "SELECT id FROM knowledge_documents WHERE knowledge_base_id = ? AND tenant_id = ? ORDER BY id",
                Long.class, kbId, tenantId);
        int deleted = 0;
        for (Long documentId : documentIds) {
            try {
                knowledgeDocumentService.delete(userId, documentId);
                deleted++;
            } catch (Exception exception) {
                log.warn("内部接口：KB 级联删除单文档失败（跳过继续） documentId={} kbId={} tenantId={} reason={}",
                        documentId, kbId, tenantId, exception.getMessage());
            }
        }
        knowledgeBaseService.delete(userId, kbId);
        log.warn("内部接口：知识库级联删除完成 kbId={} tenantId={} userId={} documentsDeleted={}/{} source=tenant-admin",
                kbId, tenantId, userId, deleted, documentIds.size());
        return Map.of("knowledgeBaseId", kbId, "documentsDeleted", deleted, "documentsTotal", documentIds.size());
    }

    /**
     * 项目链批量重解析（A5 分块参数变更后）：逐个复位并重新触发流水线，
     * PROCESSING 中的文档跳过。
     */
    public Map<String, Object> reparseProjectDocumentsBatch(Long tenantId, Long userId, Long projectId) {
        requireTenantRow("projects", projectId, tenantId);
        List<Long> documentIds = jdbcTemplate.queryForList(
                "SELECT id FROM documents WHERE project_id = ? AND tenant_id = ? "
                        + "AND status <> 'PROCESSING' ORDER BY id",
                Long.class, projectId, tenantId);
        List<Long> triggered = new ArrayList<>(documentIds.size());
        for (Long documentId : documentIds) {
            try {
                jdbcTemplate.update(
                        "UPDATE documents SET status = 'UPLOADED', retry_count = 0, error_message = NULL "
                                + "WHERE id = ? AND tenant_id = ?", documentId, tenantId);
                jdbcTemplate.update(
                        "UPDATE document_jobs SET status = 'PENDING', error_message = NULL WHERE document_id = ?",
                        documentId);
                documentProcessingService.processDocument(documentId, userId);
                triggered.add(documentId);
            } catch (Exception exception) {
                log.warn("内部接口：项目批量重解析单文档失败（跳过继续） documentId={} projectId={} tenantId={} reason={}",
                        documentId, projectId, tenantId, exception.getMessage());
            }
        }
        log.info("内部接口：项目批量重解析已触发 projectId={} tenantId={} userId={} triggered={}/{} source=tenant-admin",
                projectId, tenantId, userId, triggered.size(), documentIds.size());
        return Map.of("projectId", projectId, "triggered", triggered.size(), "total", documentIds.size());
    }

    /**
     * A13 Embedding 影子重建任务创建（需求文档 5.14 + 14.4）。
     * 复用 PC 端切换校验与任务编排（兼容性校验 → 写 A13 配置 → 建任务 → 异步执行）。
     */
    public EmbeddingRebuildJob createEmbeddingSwitch(Long tenantId, Long userId, Long kbId,
                                                     String targetModel, String reason) {
        if (kbId != null) {
            requireTenantRow("knowledge_bases", kbId, tenantId);
        }
        EmbeddingRebuildJob job = embeddingModelAdminService.switchModel(
                tenantId, null, userId, targetModel, reason);
        log.info("内部接口：A13 影子重建任务已创建 jobId={} tenantId={} userId={} kbId={} targetModel={} source=tenant-admin",
                job.getId(), tenantId, userId, kbId, targetModel);
        return job;
    }

    /** 重建任务进度查询（GET /internal/tasks/{taskId}）。 */
    public EmbeddingRebuildJob getTask(Long taskId) {
        EmbeddingRebuildJob job = rebuildJobRepository.selectById(taskId);
        if (job == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "resource not found");
        }
        return job;
    }

    /** 资源 Tenant 归属校验：不存在或不属于该租户统一 404（不泄露存在性）。 */
    private void requireTenantRow(String table, Long id, Long tenantId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE id = ? AND tenant_id = ?",
                Integer.class, id, tenantId);
        if (count == null || count == 0) {
            log.info("内部接口：资源归属校验失败 table={} id={} tenantId={}", table, id, tenantId);
            throw new ApiException(HttpStatus.NOT_FOUND, "resource not found");
        }
    }

    private String queryStatus(String table, Long id) {
        String status = jdbcTemplate.queryForObject(
                "SELECT status FROM " + table + " WHERE id = ?", String.class, id);
        return status == null ? "" : status;
    }
}
