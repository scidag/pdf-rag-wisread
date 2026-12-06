package com.wisread.repository;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.wisread.entity.PlatformConfig;
import org.apache.ibatis.annotations.Mapper;

/**
 * 平台级配置（platform_config）的数据访问接口。
 * 该表不参与租户拦截器注入（白名单），隔离由服务层显式按键过滤。
 */
@Mapper
public interface PlatformConfigRepository extends BaseRepository<PlatformConfig> {

    /** 按配置键查询单条平台配置。 */
    default PlatformConfig findByConfigKey(String configKey) {
        return selectOne(new LambdaQueryWrapper<PlatformConfig>()
                .eq(PlatformConfig::getConfigKey, configKey));
    }
}
