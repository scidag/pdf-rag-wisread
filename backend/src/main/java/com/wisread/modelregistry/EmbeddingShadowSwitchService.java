package com.wisread.modelregistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A13 影子向量切换服务（需求文档 5.14 影子重建原子性）。
 *
 * <p>重建完成且校验通过后，在单个事务内完成「切换版本 + 旧向量清理」：
 * 把 embedding_shadow 覆盖到 embedding 列并清空影子列、同步更新 embedding_model_version。
 * 两条 UPDATE 同处一个事务，要么全部生效要么全部回滚；切换期间旧向量持续可检索，
 * 失败时旧版本继续服务（天然回滚）。HNSW 索引仍指向 embedding 列，随行更新原子维护。
 */
@Service
public class EmbeddingShadowSwitchService {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingShadowSwitchService.class);

    private final JdbcTemplate jdbcTemplate;

    public EmbeddingShadowSwitchService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 原子切换：影子向量覆盖正式向量（单事务，两条 UPDATE）。
     * 仅处理影子列非空的行（即本轮实际重建的分块），已是目标版本的行不受影响。
     */
    @Transactional
    public void switchToShadow(Long tenantId, String targetModel) {
        long startNanos = System.nanoTime();
        int projectMoved = jdbcTemplate.update(
                "UPDATE document_chunks SET embedding = embedding_shadow, embedding_model_version = ?, "
                        + "embedding_shadow = NULL WHERE tenant_id = ? AND embedding_shadow IS NOT NULL",
                targetModel, tenantId);
        int kbMoved = jdbcTemplate.update(
                "UPDATE knowledge_chunks SET embedding = embedding_shadow, embedding_model_version = ?, "
                        + "embedding_shadow = NULL WHERE tenant_id = ? AND embedding_shadow IS NOT NULL",
                targetModel, tenantId);
        log.info("A13 影子向量原子切换完成 tenantId={} targetModel={} projectRows={} kbRows={} costMs={}",
                tenantId, targetModel, projectMoved, kbMoved, (System.nanoTime() - startNanos) / 1_000_000);
    }

    /** 取消/失败清理：废弃全部影子向量（旧版本继续服务）。 */
    @Transactional
    public void clearShadow(Long tenantId) {
        int projectCleared = jdbcTemplate.update(
                "UPDATE document_chunks SET embedding_shadow = NULL WHERE tenant_id = ? AND embedding_shadow IS NOT NULL",
                tenantId);
        int kbCleared = jdbcTemplate.update(
                "UPDATE knowledge_chunks SET embedding_shadow = NULL WHERE tenant_id = ? AND embedding_shadow IS NOT NULL",
                tenantId);
        log.info("A13 影子向量已清理 tenantId={} projectRows={} kbRows={}", tenantId, projectCleared, kbCleared);
    }
}
