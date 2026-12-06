package com.wisread.repository;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wisread.entity.EmbeddingRebuildJob;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

/**
 * Embedding 影子重建任务（embedding_rebuild_jobs）的数据访问接口。
 * 该表不参与租户拦截器注入（白名单，异步链路无上下文），隔离由服务层显式按 tenant_id 过滤。
 */
@Mapper
public interface EmbeddingRebuildJobRepository extends BaseRepository<EmbeddingRebuildJob> {

    /** 查询租户全部重建任务（按创建时间倒序）。 */
    default List<EmbeddingRebuildJob> findByTenantId(Long tenantId) {
        return selectList(new LambdaQueryWrapper<EmbeddingRebuildJob>()
                .eq(EmbeddingRebuildJob::getTenantId, tenantId)
                .orderByDesc(EmbeddingRebuildJob::getId));
    }

    /** 查询租户当前活跃任务（PENDING/RUNNING/SWITCHING），无则返回 null。 */
    default EmbeddingRebuildJob findActiveByTenantId(Long tenantId) {
        return selectOne(new LambdaQueryWrapper<EmbeddingRebuildJob>()
                .eq(EmbeddingRebuildJob::getTenantId, tenantId)
                .in(EmbeddingRebuildJob::getStatus, EmbeddingRebuildJob.ACTIVE_STATUSES)
                .orderByDesc(EmbeddingRebuildJob::getId)
                .last("LIMIT 1"));
    }
}
