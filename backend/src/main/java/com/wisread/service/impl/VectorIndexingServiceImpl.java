package com.wisread.service.impl;

import com.wisread.configcenter.ConfigKeyRegistry;
import com.wisread.configcenter.ConfigScope;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.service.VectorIndexingService;

import com.wisread.entity.Document;
import com.wisread.entity.User;
import com.wisread.entity.Workspace;
import com.wisread.model.TextChunk;
import com.wisread.model.ChunkSearchResult;
import com.wisread.repository.UserRepository;
import com.wisread.repository.WorkspaceRepository;
import com.wisread.tenant.TenantContext;
import org.postgresql.util.PGobject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 向量索引服务的实现（基于 PostgreSQL + pgvector，使用 JdbcTemplate 直接操作）。
 * 实现要点：
 *  - 入库：逐条 INSERT 文档片段及其向量，向量通过 {@link #toVector} 拼成 [x,y,z] 字面量交给 pgvector；
 *    SaaS 阶段一：tenant_id/workspace_id/project_id 从父 Document 行带入（原生 SQL 不经租户拦截器）。
 *  - 检索：用 pgvector 的 {@code <=>} 余弦距离算子排序，配合“租户 + 空间 + 用户 + 项目 + 文档 READY”
 *    pre-filter，仅召回当前工作空间内已解析完成（READY）的文档片段，最后 LIMIT 取 Top-N。
 *  - 检索口径（SaaS 阶段二）：A6 topK（PROJECT 级资源覆盖）与 A7 相似度阈值在最终使用点
 *    从配置中心读取；项目链阈值换算遵循文档 5.8 语义统一——distance = 1 - similarity，
 *    禁止租户直接配置距离值。配置读取失败回退调用方传参 / 不过滤，不中断检索。
 */
@Service
public class VectorIndexingServiceImpl implements VectorIndexingService {

    private static final Logger log = LoggerFactory.getLogger(VectorIndexingServiceImpl.class);

    private final JdbcTemplate jdbcTemplate;
    private final UserRepository userRepository;
    private final WorkspaceRepository workspaceRepository;
    private final ConfigService configService;

    public VectorIndexingServiceImpl(
            JdbcTemplate jdbcTemplate,
            UserRepository userRepository,
            WorkspaceRepository workspaceRepository,
            ConfigService configService
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.userRepository = userRepository;
        this.workspaceRepository = workspaceRepository;
        this.configService = configService;
    }

    /**
     * 保存分块文本与向量。
     * 为什么逐条 INSERT（而非批量）：当前 chunk 数量通常不大，且每条需携带各自的
     * chunk_index / 页码 / token 数等字段，逐条写入逻辑最简单可靠；向量以 PGobject
     * 的 vector 字面量形式绑定，避免字符串拼接注入风险。
     * 租户字段来源：本方法走 JdbcTemplate 原生 SQL，不经 MyBatis-Plus 租户拦截器，
     * tenant_id/workspace_id/project_id 必须显式写入，统一从父 Document 行取，
     * 保证卡死恢复定时任务等无上下文链路同样正确。
     */
    @Transactional
    public void saveChunks(
            Document document,
            List<TextChunk> chunks,
            List<float[]> embeddings,
            String modelVersion
    ) {
        long startNanos = System.nanoTime();
        Long documentId = document.getId();
        Long userId = document.getUserId();
        for (int i = 0; i < chunks.size(); i++) {
            TextChunk chunk = chunks.get(i);
            jdbcTemplate.update(
                    """
                    INSERT INTO document_chunks
                        (document_id, user_id, project_id, tenant_id, workspace_id,
                         chunk_index, content, page_start, page_end, location_label, token_count, embedding, embedding_model_version)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    documentId,
                    userId,
                    document.getProjectId(),
                    document.getTenantId(),
                    document.getWorkspaceId(),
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
        log.info("项目文档向量写入完成 documentId={} userId={} projectId={} workspaceId={} chunks={} model={} costMs={}",
                documentId, userId, document.getProjectId(), document.getWorkspaceId(),
                chunks.size(), modelVersion, (System.nanoTime() - startNanos) / 1_000_000);
    }

    /**
     * 删除某文档下全部 chunk（物理删除），用于文档删除或重新解析时清理旧向量。
     */
    @Transactional
    public void deleteByDocumentId(Long documentId) {
        jdbcTemplate.update("DELETE FROM document_chunks WHERE document_id = ?", documentId);
        log.debug("项目文档向量清理完成 documentId={}", documentId);
    }

    /**
     * 项目级多文档检索：在项目下所有 READY 文档的 chunks 中检索。
     * pre-filter 隔离含义（SaaS 阶段一）：
     *  - dc.tenant_id = ? / dc.workspace_id = ? 租户与工作空间硬隔离；
     *  - dc.user_id = ?                          只检索当前用户的数据（Personal 阶段 user==workspace）；
     *  - d.project_id = ?                        只检索指定项目下的文档；
     *  - d.status = 'READY'                      仅检索已成功解析入库的文档，跳过解析中/失败文档。
     * 距离用 <=> 余弦距离（越小越相似），按距离升序取 LIMIT 个最相关片段。
     */
    public List<ChunkSearchResult> searchWithContent(Long userId, Long projectId, float[] queryEmbedding, int limit) {
        long startNanos = System.nanoTime();
        long[] scope = resolveTenantScope(userId);
        // SaaS 阶段二 A6/A7（TENANT/KB/PROJECT）：最终使用点读配置，项目链带 PROJECT + projectId
        // 资源覆盖；租户/空间取自当前解析出的租户范围（与 pre-filter 一致）
        int effectiveLimit = resolveConfigTopK(scope, projectId, limit);
        Double similarityThreshold = resolveConfigSimilarityThreshold(scope, projectId);
        String sql = """
                SELECT dc.id, dc.document_id, dc.content, dc.page_start, dc.page_end, dc.location_label,
                       dc.embedding <=> CAST(? AS vector) AS distance,
                       d.filename AS document_filename
                FROM document_chunks dc
                JOIN documents d ON d.id = dc.document_id
                WHERE dc.tenant_id = ?
                  AND dc.workspace_id = ?
                  AND dc.user_id = ?
                  AND d.project_id = ?
                  AND d.status = 'READY'
                ORDER BY distance
                LIMIT ?
                """;
        List<ChunkSearchResult> results = jdbcTemplate.query(
                sql,
                (resultSet, rowNum) -> new ChunkSearchResult(
                        resultSet.getLong("id"),
                        resultSet.getLong("document_id"),
                        resultSet.getString("document_filename"),
                        resultSet.getString("content"),
                        resultSet.getInt("page_start"),
                        resultSet.getInt("page_end"),
                        resultSet.getString("location_label"),
                        resultSet.getDouble("distance")
                ),
                // 查询向量同样需转成 pgvector 字面量再绑定
                toVector(queryEmbedding),
                scope[0],
                scope[1],
                userId,
                projectId,
                effectiveLimit
        );
        // A7 相似度阈值过滤（文档 5.8 语义统一：项目链 distance = 1 - similarity，越大越严格）；
        // 阈值缺失（配置读取失败且无兜底）时不过滤，与既有行为一致
        List<ChunkSearchResult> filtered = filterBySimilarity(results, similarityThreshold, projectId);
        log.info("项目向量检索完成 userId={} projectId={} tenantId={} workspaceId={} topK={} hits={} threshold={} costMs={}",
                userId, projectId, scope[0], scope[1], effectiveLimit, filtered.size(),
                similarityThreshold, (System.nanoTime() - startNanos) / 1_000_000);
        return filtered;
    }

    /**
     * A7 相似度阈值过滤（项目链）：distance &gt; 1 - similarity 的命中丢弃（与知识库链口径一致）。
     * 阈值为 null 时不过滤。过滤前后条数并入检索完成日志，阈值过严导致全部丢弃可由此观测。
     */
    private List<ChunkSearchResult> filterBySimilarity(List<ChunkSearchResult> hits,
                                                       Double similarityThreshold, Long projectId) {
        if (similarityThreshold == null) {
            return hits;
        }
        double maxDistance = 1 - similarityThreshold;
        List<ChunkSearchResult> filtered = new ArrayList<>(hits.size());
        for (ChunkSearchResult hit : hits) {
            if (hit.distance() <= maxDistance) {
                filtered.add(hit);
            }
        }
        log.debug("项目链相似度过滤 projectId={} similarityThreshold={} maxDistance={} before={} after={}",
                projectId, similarityThreshold, maxDistance, hits.size(), filtered.size());
        return filtered;
    }

    /** A6 检索 topK 最终使用点解析（PROJECT 级覆盖优先，读取失败回退调用方传参）。 */
    private int resolveConfigTopK(long[] scope, Long projectId, int fallbackTopK) {
        try {
            Long configTopK = configService.getLong(scope[0], scope[1],
                    ConfigScope.RESOURCE_TYPE_PROJECT, projectId,
                    ConfigKeyRegistry.A6_RETRIEVAL_TOP_K.configKey());
            return configTopK != null ? configTopK.intValue() : fallbackTopK;
        } catch (Exception e) {
            log.warn("A6 topK 配置读取失败，回退调用方传参 projectId={} fallbackTopK={}", projectId, fallbackTopK, e);
            return fallbackTopK;
        }
    }

    /** A7 相似度阈值解析（PROJECT 级覆盖优先，读取失败返回 null = 不过滤，不中断检索）。 */
    private Double resolveConfigSimilarityThreshold(long[] scope, Long projectId) {
        try {
            return configService.getDouble(scope[0], scope[1],
                    ConfigScope.RESOURCE_TYPE_PROJECT, projectId,
                    ConfigKeyRegistry.A7_SIMILARITY_THRESHOLD.configKey());
        } catch (Exception e) {
            log.warn("A7 相似度阈值配置读取失败，本次不过滤 projectId={}", projectId, e);
            return null;
        }
    }

    /**
     * 解析当前租户/空间范围：优先取请求上下文（检索发生在请求线程或被 TaskDecorator
     * 复制上下文的异步线程）；上下文缺失时按 userId 回退查用户默认空间推导
     * （users/workspaces 在租户拦截器白名单中，无上下文也可安全查询）。
     *
     * @return [tenantId, workspaceId]
     */
    private long[] resolveTenantScope(Long userId) {
        TenantContext.WorkspaceContext context = TenantContext.get();
        if (context != null) {
            return new long[]{context.tenantId(), context.workspaceId()};
        }
        User user = userRepository.findById(userId).orElse(null);
        if (user == null || user.getDefaultWorkspaceId() == null) {
            throw new IllegalStateException("向量检索无法确定租户范围：TenantContext 缺失且用户无默认空间 userId=" + userId);
        }
        Workspace workspace = workspaceRepository.findById(user.getDefaultWorkspaceId()).orElse(null);
        if (workspace == null) {
            throw new IllegalStateException("向量检索无法确定租户范围：用户默认空间不存在 userId=" + userId
                    + " workspaceId=" + user.getDefaultWorkspaceId());
        }
        log.warn("向量检索 TenantContext 缺失，按用户默认空间回退 userId={} tenantId={} workspaceId={}",
                userId, workspace.getTenantId(), workspace.getId());
        return new long[]{workspace.getTenantId(), workspace.getId()};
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
            throw new IllegalStateException("failed to build pgvector literal", exception);
        }
    }
}

