package com.wisread.repository;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wisread.entity.ResourceConfig;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

/**
 * 资源级配置覆盖（resource_config）的数据访问接口。
 * 该表不参与租户拦截器注入（白名单），隔离由服务层显式按 tenant_id 过滤。
 */
@Mapper
public interface ResourceConfigRepository extends BaseRepository<ResourceConfig> {

    /** 按 (tenant, workspace, resource_type, resource_id, config_key) 唯一键查询单条覆盖。 */
    default ResourceConfig findUnique(Long tenantId, Long workspaceId, String resourceType,
                                      Long resourceId, String configKey) {
        return selectOne(new LambdaQueryWrapper<ResourceConfig>()
                .eq(ResourceConfig::getTenantId, tenantId)
                .eq(ResourceConfig::getWorkspaceId, workspaceId)
                .eq(ResourceConfig::getResourceType, resourceType)
                .eq(ResourceConfig::getResourceId, resourceId)
                .eq(ResourceConfig::getConfigKey, configKey));
    }

    /** 查询租户全部资源级覆盖（全量有效配置批量加载用）。 */
    default List<ResourceConfig> findByTenantId(Long tenantId) {
        return selectList(new LambdaQueryWrapper<ResourceConfig>()
                .eq(ResourceConfig::getTenantId, tenantId));
    }

    /** 查询指定资源的全部覆盖（配置中心页展示用）。 */
    default List<ResourceConfig> findByResource(Long tenantId, Long workspaceId,
                                                String resourceType, Long resourceId) {
        return selectList(new LambdaQueryWrapper<ResourceConfig>()
                .eq(ResourceConfig::getTenantId, tenantId)
                .eq(ResourceConfig::getWorkspaceId, workspaceId)
                .eq(ResourceConfig::getResourceType, resourceType)
                .eq(ResourceConfig::getResourceId, resourceId));
    }
}
