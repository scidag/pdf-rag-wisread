package com.wisread.repository;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wisread.entity.TenantConfig;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

/**
 * 租户级配置覆盖（tenant_config）的数据访问接口。
 * 该表不参与租户拦截器注入（白名单），隔离由服务层显式按 tenant_id 过滤。
 */
@Mapper
public interface TenantConfigRepository extends BaseRepository<TenantConfig> {

    /** 按租户 + 配置键查询单条覆盖记录。 */
    default TenantConfig findByTenantIdAndConfigKey(Long tenantId, String configKey) {
        return selectOne(new LambdaQueryWrapper<TenantConfig>()
                .eq(TenantConfig::getTenantId, tenantId)
                .eq(TenantConfig::getConfigKey, configKey));
    }

    /** 查询租户全部覆盖记录。 */
    default List<TenantConfig> findByTenantId(Long tenantId) {
        return selectList(new LambdaQueryWrapper<TenantConfig>()
                .eq(TenantConfig::getTenantId, tenantId));
    }
}
