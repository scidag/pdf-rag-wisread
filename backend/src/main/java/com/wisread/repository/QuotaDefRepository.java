package com.wisread.repository;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wisread.entity.QuotaDef;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;
import java.util.Optional;

/**
 * 配额定义（QuotaDef）的数据访问接口。
 * 基于 MyBatis-Plus，继承自 {@link BaseRepository}。
 * 注意：quota_defs 在租户拦截器白名单内（跨租户管理表），所有查询必须显式携带 tenant_id 条件。
 */
@Mapper
public interface QuotaDefRepository extends BaseRepository<QuotaDef> {

    /**
     * 按作用域 + 配额键查询单条配额定义。
     * workspaceId 为 NULL 时查询 Tenant 总额度（workspace_id IS NULL），
     * 非 NULL 时查询单 Workspace 额度（workspace_id = ?）。
     *
     * @param tenantId    租户 id
     * @param workspaceId 工作空间 id；null 表示查 Tenant 总额度
     * @param quotaKey    配额键
     * @return 配额定义 Optional；未配置则为空
     */
    default Optional<QuotaDef> findByTenantIdAndWorkspaceIdAndQuotaKey(Long tenantId, Long workspaceId, String quotaKey) {
        LambdaQueryWrapper<QuotaDef> wrapper = new LambdaQueryWrapper<QuotaDef>()
                .eq(QuotaDef::getTenantId, tenantId)
                .eq(QuotaDef::getQuotaKey, quotaKey);
        if (workspaceId == null) {
            wrapper.isNull(QuotaDef::getWorkspaceId);
        } else {
            wrapper.eq(QuotaDef::getWorkspaceId, workspaceId);
        }
        return Optional.ofNullable(selectOne(wrapper));
    }

    /**
     * 查询租户下全部配额定义（含 Tenant 总额度与各 Workspace 级）。
     * 供配额自查页解析生效上限使用。
     *
     * @param tenantId 租户 id
     * @return 配额定义列表
     */
    default List<QuotaDef> findAllByTenantId(Long tenantId) {
        return selectList(new LambdaQueryWrapper<QuotaDef>()
                .eq(QuotaDef::getTenantId, tenantId));
    }
}
