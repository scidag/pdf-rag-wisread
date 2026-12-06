package com.wisread.service.impl;

import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.ConfigScope;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.model.KnowledgeChunkSearchResult;
import com.wisread.model.KnowledgeChunkSourceView;
import com.wisread.model.KnowledgeChunkView;
import com.wisread.model.TextChunk;
import com.wisread.service.KnowledgeVectorIndexingService;
import com.wisread.tenant.TenantContext;
import org.postgresql.util.PGobject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 知识库向量索引服务的实现（基于 PostgreSQL + pgvector，使用 JdbcTemplate 直接操作）。
 * 实现要点（与项目链路的 VectorIndexingServiceImpl 同一套技术模式，但表与代码完全独立）：
 *  - 入库：逐条 INSERT 知识库文档切片及其向量，另写 knowledge_base_id 冗余列供知识库级过滤与统计；
 *  - 检索：用 pgvector 的 {@code <=>} 余弦距离算子排序，配合“用户 + 知识库 + 文档 INDEXED”三重隔离，
 *    仅召回当前用户、当前知识库下、已索引完成的文档片段，最后 LIMIT 取 Top-N；
 *  - 向量以 PGobject 的 vector 字面量形式绑定，避免字符串拼接注入风险。
 */
@Service
public class KnowledgeVectorIndexingServiceImpl implements KnowledgeVectorIndexingService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeVectorIndexingServiceImpl.class);

    private final JdbcTemplate jdbcTemplate;
    private final ConfigService configService;

    public KnowledgeVectorIndexingServiceImpl(JdbcTemplate jdbcTemplate, ConfigService configService) {
        this.jdbcTemplate = jdbcTemplate;
        this.configService = configService;
    }

    /**
     * 保存分块文本与向量到 knowledge_chunks。
     * 为什么逐条 INSERT（而非批量）：当前 chunk 数量通常不大，且每条需携带各自的
     * chunk_index / 页码 / token 数等字段，逐条写入逻辑最简单可靠。
     * 租户隔离（SaaS 阶段一）：JdbcTemplate 直连绕过 MyBatis-Plus 租户拦截器，
     * tenant_id / workspace_id 由调用方从父实体 KnowledgeDocument 行取值显式写入，
     * 保证定时恢复等无上下文路径也能落正确的租户归属。
     */
    @Override
    @Transactional
    public void saveChunks(
            Long knowledgeBaseId,
            Long documentId,
            Long userId,
            Long tenantId,
            Long workspaceId,
            List<TextChunk> chunks,
            List<float[]> embeddings,
            String modelVersion
    ) {
        long startNanos = System.nanoTime();
        for (int i = 0; i < chunks.size(); i++) {
            TextChunk chunk = chunks.get(i);
            jdbcTemplate.update(
                    """
                    INSERT INTO knowledge_chunks
                        (document_id, knowledge_base_id, user_id, tenant_id, workspace_id,
                         chunk_index, content, page_start, page_end, location_label, token_count,
                         embedding, embedding_model_version)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    documentId,
                    knowledgeBaseId,
                    userId,
                    tenantId,
                    workspaceId,
                    i,
                    chunk.content(),
                    chunk.pageStart(),
                    chunk.pageEnd(),
                    chunk.locationLabel(),
                    chunk.tokenCount(),
                    toVector(embeddings.get(i)),
                    modelVersion
            );
        }
        log.info("知识库文档向量写入完成 documentId={} knowledgeBaseId={} userId={} workspaceId={} chunks={} model={} costMs={}",
                documentId, knowledgeBaseId, userId, workspaceId, chunks.size(), modelVersion,
                (System.nanoTime() - startNanos) / 1_000_000);
    }

    /**
     * 删除某知识库文档下全部 chunk（物理删除），用于文档删除或重新解析时清理旧向量。
     */
    @Override
    @Transactional
    public void deleteByDocumentId(Long documentId) {
        jdbcTemplate.update("DELETE FROM knowledge_chunks WHERE document_id = ?", documentId);
        log.debug("知识库文档向量清理完成 documentId={}", documentId);
    }

    /**
     * 知识库级多文档检索：在知识库下所有 INDEXED 文档的 chunks 中检索。
     * 隔离含义：
     *  - kc.user_id = ?           只检索当前用户的数据（用户隔离）；
     *  - kc.tenant_id = ? AND kc.workspace_id = ?  租户/空间 pre-filter（SaaS 阶段一，
     *                             JdbcTemplate 绕过租户拦截器，须显式过滤；取自 TenantContext，
     *                             上下文缺失时降级为仅 user_id 过滤并记录 WARN）；
     *  - kc.knowledge_base_id = ? 只检索指定知识库下的切片（冗余列直接过滤，无需再 JOIN 知识库表）；
     *  - kd.status = 'INDEXED'    仅检索已成功索引的知识库文档，跳过处理中/失败文档。
     * 距离用 <=> 余弦距离（越小越相似），按距离升序取 LIMIT 个最相关片段。
     */
    @Override
    public List<KnowledgeChunkSearchResult> searchKnowledgeChunks(
            Long userId,
            Long knowledgeBaseId,
            float[] queryEmbedding,
            int topK
    ) {
        long startNanos = System.nanoTime();
        // 租户 pre-filter：请求线程从 TenantContext 取值，缺失时降级（不中断检索主链路）
        TenantContext.WorkspaceContext context = TenantContext.get();
        String tenantFilterSql = "";
        if (context != null) {
            tenantFilterSql = "  AND kc.tenant_id = ?\n  AND kc.workspace_id = ?\n";
        } else {
            log.warn("知识库向量检索缺少租户上下文，降级为仅 user_id 过滤 userId={} knowledgeBaseId={}",
                    userId, knowledgeBaseId);
        }
        // SaaS 阶段二 A6（a6_retrieval_top_k，TENANT/KB/PROJECT）：最终使用点读配置，
        // KB 级资源覆盖带 kbId；读取失败回退调用方传入的 topK（编排器已按配置解析，此处兜底）
        int effectiveTopK = resolveConfigTopK(context, knowledgeBaseId, topK);
        String sql = """
                SELECT kc.id, kc.document_id, kd.filename AS document_filename, kc.content,
                       kc.page_start, kc.page_end, kc.location_label,
                       kc.embedding <=> CAST(? AS vector) AS distance
                FROM knowledge_chunks kc
                JOIN knowledge_documents kd ON kd.id = kc.document_id
                WHERE kc.user_id = ?
                  AND kc.knowledge_base_id = ?
                  AND kd.status = 'INDEXED'
                """
                + tenantFilterSql
                + """
                ORDER BY distance
                LIMIT ?
                """;
        List<Object> parameters = new ArrayList<>();
        // 查询向量同样需转成 pgvector 字面量再绑定
        parameters.add(toVector(queryEmbedding));
        parameters.add(userId);
        parameters.add(knowledgeBaseId);
        if (context != null) {
            parameters.add(context.tenantId());
            parameters.add(context.workspaceId());
        }
        parameters.add(effectiveTopK);
        List<KnowledgeChunkSearchResult> results = jdbcTemplate.query(
                sql,
                (resultSet, rowNum) -> new KnowledgeChunkSearchResult(
                        resultSet.getLong("id"),
                        resultSet.getLong("document_id"),
                        resultSet.getString("document_filename"),
                        resultSet.getString("content"),
                        resultSet.getInt("page_start"),
                        resultSet.getInt("page_end"),
                        resultSet.getString("location_label"),
                        resultSet.getDouble("distance")
                ),
                parameters.toArray()
        );
        log.info("知识库向量检索完成 userId={} knowledgeBaseId={} workspaceId={} topK={} hits={} tenantFiltered={} costMs={}",
                userId, knowledgeBaseId, context == null ? null : context.workspaceId(),
                effectiveTopK, results.size(), context != null, (System.nanoTime() - startNanos) / 1_000_000);
        return results;
    }

    /**
     * A6 检索 topK 的最终使用点解析（SaaS 阶段二）：配置中心（TENANT/KB 层级，KB 级覆盖带 kbId）
     * 优先，读取失败或无值回退调用方传入的 topK（编排器已按 A6/库配置解析）。
     * 配置读取失败不中断检索：WARN 后回退传参值。
     */
    private int resolveConfigTopK(TenantContext.WorkspaceContext context, Long knowledgeBaseId, int fallbackTopK) {
        try {
            Long configTopK = configService.getLong(
                    context == null ? null : context.tenantId(),
                    context == null ? null : context.workspaceId(),
                    ConfigScope.RESOURCE_TYPE_KB,
                    knowledgeBaseId,
                    ConfigKeyRegistry.A6_RETRIEVAL_TOP_K.configKey());
            return configTopK != null ? configTopK.intValue() : fallbackTopK;
        } catch (Exception e) {
            log.warn("A6 topK 配置读取失败，回退调用方传参 knowledgeBaseId={} fallbackTopK={}",
                    knowledgeBaseId, fallbackTopK, e);
            return fallbackTopK;
        }
    }

    /**
     * 按切片 ID 批量查询切片引用视图：JOIN knowledge_documents 带出文件名，
     * WHERE 强制 kc.user_id = ? 保证越权用户的切片不可见；租户 pre-filter（SaaS 阶段一）
     * 从 TenantContext 追加 tenant_id/workspace_id 条件，上下文缺失时降级并记录 WARN；
     * IN 占位符按入参个数动态拼接（只拼占位符，值仍走参数绑定，无注入风险），
     * 不查 embedding 列（回看引用场景无需向量）。
     */
    @Override
    public List<KnowledgeChunkSourceView> findViewsByIds(Long userId, Collection<Long> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return List.of();
        }
        TenantContext.WorkspaceContext context = TenantContext.get();
        String tenantFilterSql = "";
        if (context != null) {
            tenantFilterSql = "  AND kc.tenant_id = ?\n  AND kc.workspace_id = ?\n";
        } else {
            log.warn("知识库切片引用查询缺少租户上下文，降级为仅 user_id 过滤 userId={} chunkIds={}",
                    userId, chunkIds.size());
        }
        String placeholders = chunkIds.stream().map(id -> "?").collect(Collectors.joining(", "));
        String sql = """
                SELECT kc.id, kc.document_id, kd.filename AS document_filename, kc.content,
                       kc.page_start, kc.page_end, kc.location_label
                FROM knowledge_chunks kc
                JOIN knowledge_documents kd ON kd.id = kc.document_id
                WHERE kc.user_id = ?
                """
                + tenantFilterSql
                + ("  AND kc.id IN (%s)\n").formatted(placeholders);
        List<Object> parameters = new ArrayList<>();
        parameters.add(userId);
        if (context != null) {
            parameters.add(context.tenantId());
            parameters.add(context.workspaceId());
        }
        parameters.addAll(chunkIds);
        return jdbcTemplate.query(
                sql,
                (resultSet, rowNum) -> new KnowledgeChunkSourceView(
                        resultSet.getLong("id"),
                        resultSet.getLong("document_id"),
                        resultSet.getString("document_filename"),
                        resultSet.getString("content"),
                        resultSet.getInt("page_start"),
                        resultSet.getInt("page_end"),
                        resultSet.getString("location_label")
                ),
                parameters.toArray()
        );
    }

    /**
     * 分页列出某文档的切片明细：按 chunk_index 升序，LIMIT/OFFSET 分页，
     * 不查询 embedding 列（向量体积大且分页展示场景无需返回）。
     */
    @Override
    public List<KnowledgeChunkView> listChunksByDocumentId(Long documentId, int offset, int limit) {
        String sql = """
                SELECT chunk_index, content, page_start, page_end, location_label, token_count
                FROM knowledge_chunks
                WHERE document_id = ?
                ORDER BY chunk_index
                LIMIT ? OFFSET ?
                """;
        return jdbcTemplate.query(
                sql,
                (resultSet, rowNum) -> new KnowledgeChunkView(
                        resultSet.getInt("chunk_index"),
                        resultSet.getString("content"),
                        resultSet.getInt("page_start"),
                        resultSet.getInt("page_end"),
                        resultSet.getString("location_label"),
                        resultSet.getInt("token_count")
                ),
                documentId,
                limit,
                offset
        );
    }

    /**
     * 统计某文档下的切片总数，供分页接口返回 total。
     */
    @Override
    public long countByDocumentId(Long documentId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM knowledge_chunks WHERE document_id = ?",
                Long.class,
                documentId
        );
        return count != null ? count : 0L;
    }

    /**
     * 将 float[] 转换为 pgvector 可识别的向量字面量。
     * 为什么用 PGobject：把 [x,y,z] 字符串声明为 SQL 类型 "vector" 后交由驱动绑定，
     * 既避免手写拼接带来的 SQL 注入风险，也确保类型正确映射到 pgvector 列。
     */
    private PGobject toVector(float[] values) {
        String literal = IntStream.range(0, values.length)
                .mapToObj(index -> String.valueOf(values[index]))
                // 用逗号连接并包裹为 [..] 字面量，符合 pgvector 文本格式
                .collect(Collectors.joining(",", "[", "]"));
        try {
            PGobject vector = new PGobject();
            vector.setType("vector");
            vector.setValue(literal);
            return vector;
        } catch (SQLException exception) {
            throw new IllegalStateException("构建 pgvector 向量字面量失败", exception);
        }
    }
}
