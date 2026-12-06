package com.wisread.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.wisread.configcenter.service.ConfigService;
import com.wisread.entity.UserMemory;
import com.wisread.exception.ApiException;
import com.wisread.repository.UserMemoryRepository;
import com.wisread.service.EmbeddingService;
import com.wisread.service.UserMemoryService;
import com.wisread.tenant.TenantContext;
import org.postgresql.util.PGobject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.SQLException;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 长期用户记忆服务实现。
 *
 * <p>实现要点：
 * <ul>
 *   <li>向量写入与检索走 JdbcTemplate + pgvector 字面量（对齐 {@code VectorIndexingServiceImpl} 的做法），
 *       生命周期查询走 MyBatis-Plus（{@code UserMemoryRepository}）。</li>
 *   <li>检索强制 user_id = ? 且 status='ACTIVE'（多租户隔离），相似度低于注入阈值的不返回。</li>
 *   <li>save 内置去重（相似度 ≥ dedup 阈值视为同一条信息，旧记忆置 SUPERSEDED）与超限淘汰
 *       （按 importance 升序 + created_at 升序置 DELETED），防止单用户记忆无限膨胀。</li>
 *   <li>注入阈值/去重阈值/单用户上限从配置中心 a11_memory_params（TENANT 层级）按调用读取，
 *       字段缺失或读取失败回退 yml 同名默认值（发版级兜底）。</li>
 * </ul>
 */
@Service
public class UserMemoryServiceImpl implements UserMemoryService {

    private static final Logger log = LoggerFactory.getLogger(UserMemoryServiceImpl.class);

    /** a11_memory_params 配置键（V13 种子，TENANT 层级）。 */
    private static final String KEY_A11_MEMORY_PARAMS = "a11_memory_params";

    // a11 未配置/字段缺失/读取失败时的兜底值（与原 yml 默认一致）
    private static final double DEFAULT_INJECT_MIN_SIMILARITY = 0.55;
    private static final double DEFAULT_DEDUP_SIMILARITY = 0.92;
    private static final int DEFAULT_MAX_MEMORIES_PER_USER = 200;

    // 注意：本类走 JdbcTemplate 原生 SQL，不经 MyBatis-Plus 租户拦截器，
    // tenant_id/workspace_id 必须在此显式写入（值取自 TenantContext）
    private static final String INSERT_SQL = """
            INSERT INTO user_memory
                (user_id, tenant_id, workspace_id, content, category, importance, status, source_conversation_id, embedding, embedding_model_version)
            VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?)
            """;

    private static final String SEARCH_SQL = """
            SELECT id, content, category, importance, status, source_conversation_id, created_at,
                   1 - (embedding <=> CAST(? AS vector)) AS similarity
            FROM user_memory
            WHERE user_id = ?
              AND status = 'ACTIVE'
              AND embedding IS NOT NULL
            ORDER BY embedding <=> CAST(? AS vector)
            LIMIT ?
            """;

    private final UserMemoryRepository userMemoryRepository;
    private final JdbcTemplate jdbcTemplate;
    private final EmbeddingService embeddingService;
    private final ConfigService configService;
    private final String embeddingModelVersion;

    public UserMemoryServiceImpl(
            UserMemoryRepository userMemoryRepository,
            JdbcTemplate jdbcTemplate,
            EmbeddingService embeddingService,
            ConfigService configService,
            @Value("${spring.ai.dashscope.embedding.options.model:qwen3.7-text-embedding-flash}") String embeddingModelVersion
    ) {
        this.userMemoryRepository = userMemoryRepository;
        this.jdbcTemplate = jdbcTemplate;
        this.embeddingService = embeddingService;
        this.configService = configService;
        this.embeddingModelVersion = embeddingModelVersion;
    }

    /**
     * 向量检索该用户的活跃记忆。
     * 为什么复用问答链路的 query 向量：改写后的问题已完整表达意图，直接复用可省一次 Embedding 调用。
     */
    public List<UserMemory> search(Long userId, float[] queryEmbedding, int topK) {
        return searchHits(userId, queryEmbedding, topK).stream()
                .filter(hit -> hit.similarity() >= injectMinSimilarity())
                .map(MemoryHit::memory)
                .toList();
    }

    /**
     * 新增记忆：向量化 → 去重（替代旧记忆）→ 插入 → 超限淘汰。
     */
    public void save(Long userId, String content, String category, int importance, Long sourceConversationId) {
        float[] embedding = embeddingService.embed(List.of(content), userId).get(0);
        // 去重：与最相似的现有 ACTIVE 记忆比对，命中阈值说明是同一条信息的重复/更新
        List<MemoryHit> nearest = searchHits(userId, embedding, 1);
        if (!nearest.isEmpty() && nearest.get(0).similarity() >= dedupSimilarity()) {
            supersede(userId, nearest.get(0).memory().getId());
        }
        // SaaS 阶段一：原生 SQL 不经租户拦截器，租户/空间值取自上下文；
        // 异步提取链路由 TaskDecorator 复制上下文，缺失时 WARN 并留空（不影响记忆主流程）
        TenantContext.WorkspaceContext context = TenantContext.get();
        if (context == null) {
            log.warn("写入用户记忆时缺少 TenantContext，tenant_id/workspace_id 留空 userId={}", userId);
        }
        jdbcTemplate.update(
                INSERT_SQL,
                userId,
                context == null ? null : context.tenantId(),
                context == null ? null : context.workspaceId(),
                content,
                category,
                importance,
                sourceConversationId,
                toVector(embedding),
                embeddingModelVersion
        );
        log.info("用户记忆写入完成 userId={} workspaceId={} category={} importance={} sourceConversationId={}",
                userId, context == null ? null : context.workspaceId(), category, importance, sourceConversationId);
        evictOverLimit(userId);
    }

    /**
     * 将旧记忆置为 SUPERSEDED（保留原内容供审计），归属不符返回 404。
     */
    public void supersede(Long userId, Long oldId) {
        UserMemory memory = findOwned(userId, oldId);
        memory.setStatus("SUPERSEDED");
        userMemoryRepository.updateById(memory);
    }

    /**
     * 用户记忆管理列表（仅 ACTIVE）。
     */
    public List<UserMemory> listActive(Long userId) {
        return userMemoryRepository.findActiveByUserId(userId);
    }

    /**
     * 删除记忆（软删 DELETED），归属不符返回 404。
     */
    public void delete(Long userId, Long id) {
        UserMemory memory = findOwned(userId, id);
        memory.setStatus("DELETED");
        userMemoryRepository.updateById(memory);
    }

    /**
     * 超限淘汰：ACTIVE 记忆数超过上限时，按 importance 升序 + created_at 升序置 DELETED。
     * 为什么软删：保留审计痕迹，与用户删除行为同路径处理。
     */
    private void evictOverLimit(long userId) {
        long active = userMemoryRepository.countActiveByUserId(userId);
        int overflow = (int) (active - maxMemoriesPerUser());
        if (overflow <= 0) {
            return;
        }
        List<UserMemory> candidates = userMemoryRepository.findEvictionCandidates(userId, overflow);
        for (UserMemory candidate : candidates) {
            candidate.setStatus("DELETED");
            userMemoryRepository.updateById(candidate);
        }
        log.info("用户记忆超限淘汰完成 userId={} active={} maxMemoriesPerUser={} evicted={}",
                userId, active, maxMemoriesPerUser(), candidates.size());
    }

    // ------------------------------------------------------------------
    // A11 记忆参数（a11_memory_params，TENANT 层级，字段缺失回退内置默认）
    // ------------------------------------------------------------------

    /** 读取 a11_memory_params（TENANT 层级）；无租户上下文或读取失败返回 null（走内置默认）。 */
    private JsonNode readMemoryParams() {
        Long tenantId = TenantContext.getTenantId();
        if (tenantId == null) {
            log.warn("读取 A11 记忆参数时缺少 TenantContext，使用内置默认值");
            return null;
        }
        try {
            return configService.getJson(tenantId, KEY_A11_MEMORY_PARAMS);
        } catch (Exception exception) {
            log.warn("读取 A11 记忆参数失败，回退内置默认值 tenantId={}", tenantId, exception);
            return null;
        }
    }

    /** 注入最低余弦相似度（a11 injectMinSimilarity，缺省 0.55）。 */
    private double injectMinSimilarity() {
        JsonNode node = readMemoryParams();
        return node != null && node.path("injectMinSimilarity").isNumber()
                ? node.path("injectMinSimilarity").asDouble() : DEFAULT_INJECT_MIN_SIMILARITY;
    }

    /** 去重阈值（a11 dedupSimilarity，缺省 0.92）。 */
    private double dedupSimilarity() {
        JsonNode node = readMemoryParams();
        return node != null && node.path("dedupSimilarity").isNumber()
                ? node.path("dedupSimilarity").asDouble() : DEFAULT_DEDUP_SIMILARITY;
    }

    /** 单用户 ACTIVE 记忆上限（a11 maxMemoriesPerUser，缺省 200）。 */
    private int maxMemoriesPerUser() {
        JsonNode node = readMemoryParams();
        return node != null && node.path("maxMemoriesPerUser").isNumber()
                ? Math.max(0, node.path("maxMemoriesPerUser").asInt()) : DEFAULT_MAX_MEMORIES_PER_USER;
    }

    /**
     * 校验记忆归属当前用户，不存在或越权统一 404（不暴露他人数据存在性）。
     */
    private UserMemory findOwned(Long userId, Long id) {
        UserMemory memory = userMemoryRepository.selectOne(new LambdaQueryWrapper<UserMemory>()
                .eq(UserMemory::getId, id)
                .eq(UserMemory::getUserId, userId));
        if (memory == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "memory not found");
        }
        return memory;
    }

    /**
     * 向量检索底层实现：返回带相似度的命中项（供注入阈值过滤与去重比对）。
     */
    private List<MemoryHit> searchHits(long userId, float[] queryEmbedding, int topK) {
        PGobject vector = toVector(queryEmbedding);
        return jdbcTemplate.query(
                SEARCH_SQL,
                (resultSet, rowNum) -> {
                    // 检索结果仅需 id 与 content（注入拼接 / 去重替代），其余字段不回填
                    UserMemory memory = new UserMemory();
                    memory.setId(resultSet.getLong("id"));
                    memory.setContent(resultSet.getString("content"));
                    return new MemoryHit(memory, resultSet.getDouble("similarity"));
                },
                vector,
                userId,
                // ORDER BY 中的 CAST(? AS vector) 也需绑定同一向量（SQL 共 4 个占位符）
                vector,
                topK
        );
    }

    /**
     * 检索命中项：记忆对象 + 余弦相似度（1 - 距离）。
     */
    private record MemoryHit(UserMemory memory, double similarity) {
    }

    /**
     * 将 float[] 转换为 pgvector 向量字面量（PGobject 绑定，避免拼接注入），
     * 与 {@code VectorIndexingServiceImpl#toVector} 同构。
     */
    private PGobject toVector(float[] values) {
        String literal = IntStream.range(0, values.length)
                .mapToObj(index -> String.valueOf(values[index]))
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
