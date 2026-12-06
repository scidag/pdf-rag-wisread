package com.wisread.modelregistry;

import com.wisread.entity.EmbeddingRebuildJob;
import com.wisread.model.EmbeddingAttribution;
import com.wisread.repository.EmbeddingRebuildJobRepository;
import com.wisread.service.EmbeddingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A13 影子重建任务执行器（需求文档 5.14，SaaS 阶段二）。
 *
 * <p>执行流程（重建期间旧向量持续可检索，检索 SQL 不变）：
 * <ol>
 *   <li>RUNNING：按 id 游标分批读取存量分块文本（排除已是目标版本的行），调用目标模型
 *       向量化（{@link EmbeddingService#embedWithModel}，用量经配额引擎计量），写入影子列
 *       embedding_shadow，每批回写任务进度；</li>
 *   <li>全量生成后校验：两表均无剩余待重建行；</li>
 *   <li>SWITCHING → COMPLETED：{@link EmbeddingShadowSwitchService#switchToShadow}
 *       单事务原子切换（失败自动回滚，旧版本继续服务）；</li>
 *   <li>任何一步异常：任务标记 FAILED（影子数据保留供续传），ERROR 带堆栈。</li>
 * </ol>
 *
 * <p>本执行器走 {@code documentTaskExecutor} 线程池（与文档处理隔离），
 * 直接用 JdbcTemplate 原生 SQL（不经租户拦截器，tenant_id 显式过滤）。
 */
@Service
public class EmbeddingRebuildJobRunner {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingRebuildJobRunner.class);

    /** 每批重建的分块数（id 游标步长；批量 Embedding 内部再按 A19 切分请求）。 */
    private static final int SHADOW_BATCH_SIZE = 64;

    private final EmbeddingRebuildJobRepository rebuildJobRepository;
    private final EmbeddingService embeddingService;
    private final EmbeddingShadowSwitchService shadowSwitchService;
    private final JdbcTemplate jdbcTemplate;

    public EmbeddingRebuildJobRunner(EmbeddingRebuildJobRepository rebuildJobRepository,
                                     EmbeddingService embeddingService,
                                     EmbeddingShadowSwitchService shadowSwitchService,
                                     JdbcTemplate jdbcTemplate) {
        this.rebuildJobRepository = rebuildJobRepository;
        this.embeddingService = embeddingService;
        this.shadowSwitchService = shadowSwitchService;
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 异步执行重建任务（@Async，任务创建方立即返回）。 */
    @Async("documentTaskExecutor")
    public void runJob(Long jobId) {
        EmbeddingRebuildJob job = rebuildJobRepository.selectById(jobId);
        if (job == null) {
            log.error("A13 重建任务不存在 jobId={}", jobId);
            return;
        }
        if (!EmbeddingRebuildJob.STATUS_PENDING.equals(job.getStatus())) {
            log.warn("A13 重建任务状态非 PENDING，跳过执行 jobId={} status={}", jobId, job.getStatus());
            return;
        }
        job.setStatus(EmbeddingRebuildJob.STATUS_RUNNING);
        job.setStartedAt(Instant.now());
        rebuildJobRepository.updateById(job);
        log.info("A13 影子重建开始 jobId={} tenantId={} targetModel={} scope(project/kb)={}/{}",
                jobId, job.getTenantId(), job.getTargetModel(), job.getScopeProjectChunks(), job.getScopeKbChunks());
        try {
            rebuildTable("document_chunks", job);
            rebuildTable("knowledge_chunks", job);
            // 全量生成校验：两表均无剩余待重建行才允许进入切换阶段
            long remaining = countPending(job.getTenantId(), job.getTargetModel());
            if (remaining > 0) {
                throw new IllegalStateException("影子重建校验失败：仍有 " + remaining + " 条分块未生成影子向量");
            }
            job.setStatus(EmbeddingRebuildJob.STATUS_SWITCHING);
            rebuildJobRepository.updateById(job);
            shadowSwitchService.switchToShadow(job.getTenantId(), job.getTargetModel());
            job.setStatus(EmbeddingRebuildJob.STATUS_COMPLETED);
            job.setSwitchAt(Instant.now());
            job.setCompletedAt(Instant.now());
            rebuildJobRepository.updateById(job);
            log.info("A13 影子重建完成 jobId={} tenantId={} targetModel={} projectChunks={} kbChunks={}",
                    jobId, job.getTenantId(), job.getTargetModel(),
                    job.getRebuiltProjectChunks(), job.getRebuiltKbChunks());
        } catch (Exception exception) {
            job.setStatus(EmbeddingRebuildJob.STATUS_FAILED);
            job.setErrorMessage(truncateMessage(exception.getMessage()));
            job.setCompletedAt(Instant.now());
            rebuildJobRepository.updateById(job);
            log.error("A13 影子重建失败（旧版本继续服务，影子数据保留供续传） jobId={} tenantId={} targetModel={}",
                    jobId, job.getTenantId(), job.getTargetModel(), exception);
        }
    }

    /** 单表影子重建：id 游标分批 读取 → 目标模型向量化 → 写影子列 → 回写进度。 */
    private void rebuildTable(String table, EmbeddingRebuildJob job) {
        String selectSql = "SELECT id, content FROM " + table
                + " WHERE tenant_id = ? AND embedding_shadow IS NULL "
                + "AND (embedding_model_version IS NULL OR embedding_model_version <> ?) "
                + "ORDER BY id LIMIT " + SHADOW_BATCH_SIZE;
        String updateSql = "UPDATE " + table + " SET embedding_shadow = CAST(? AS vector) WHERE id = ?";
        boolean kbChain = "knowledge_chunks".equals(table);
        long rebuilt = kbChain ? job.getRebuiltKbChunks() : job.getRebuiltProjectChunks();
        while (true) {
            // 用户主动取消：立即停止写入影子向量
            EmbeddingRebuildJob current = rebuildJobRepository.selectById(job.getId());
            if (current == null || !EmbeddingRebuildJob.STATUS_RUNNING.equals(current.getStatus())) {
                log.info("A13 影子重建中止（任务已取消或状态变更） jobId={} table={}", job.getId(), table);
                return;
            }
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(selectSql,
                    job.getTenantId(), job.getTargetModel());
            if (rows.isEmpty()) {
                break;
            }
            List<Long> ids = new ArrayList<>(rows.size());
            List<String> contents = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                ids.add(((Number) row.get("id")).longValue());
                contents.add((String) row.get("content"));
            }
            // 目标模型向量化（用量经配额引擎计量，token_type=EMBEDDING，归属租户级）
            List<float[]> vectors = embeddingService.embedWithModel(contents, job.getTargetModel(),
                    job.getTriggeredBy(), new EmbeddingAttribution(job.getTenantId(), null, null, null));
            if (vectors.size() != ids.size()) {
                throw new IllegalStateException("影子重建向量数量不匹配 table=" + table
                        + " expected=" + ids.size() + " actual=" + vectors.size());
            }
            for (int i = 0; i < ids.size(); i++) {
                jdbcTemplate.update(updateSql, toVectorLiteral(vectors.get(i)), ids.get(i));
            }
            rebuilt += ids.size();
            if (kbChain) {
                job.setRebuiltKbChunks(rebuilt);
            } else {
                job.setRebuiltProjectChunks(rebuilt);
            }
            rebuildJobRepository.updateById(job);
            log.debug("A13 影子重建批次完成 jobId={} table={} batch={} rebuilt={}",
                    job.getId(), table, ids.size(), rebuilt);
        }
        if (kbChain) {
            job.setRebuiltKbChunks(rebuilt);
        } else {
            job.setRebuiltProjectChunks(rebuilt);
        }
        log.info("A13 影子重建单表完成 jobId={} table={} rebuilt={}", job.getId(), table, rebuilt);
    }

    /** 两表剩余待重建分块总数（影子列为空且版本非目标）。 */
    private long countPending(Long tenantId, String targetModel) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT (SELECT COUNT(*) FROM document_chunks WHERE tenant_id = ? AND embedding_shadow IS NULL "
                        + "AND (embedding_model_version IS NULL OR embedding_model_version <> ?)) "
                        + "+ (SELECT COUNT(*) FROM knowledge_chunks WHERE tenant_id = ? AND embedding_shadow IS NULL "
                        + "AND (embedding_model_version IS NULL OR embedding_model_version <> ?))",
                Long.class, tenantId, targetModel, tenantId, targetModel);
        return count == null ? 0 : count;
    }

    /** float[] 转 pgvector 字面量（与 VectorIndexingServiceImpl 同规则）。 */
    private String toVectorLiteral(float[] vector) {
        StringBuilder builder = new StringBuilder(vector.length * 8 + 2);
        builder.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(vector[i]);
        }
        return builder.append(']').toString();
    }

    /** 失败原因截断到表字段上限。 */
    private String truncateMessage(String message) {
        if (message == null) {
            return "unknown error";
        }
        return message.length() > 1000 ? message.substring(0, 1000) : message;
    }
}
