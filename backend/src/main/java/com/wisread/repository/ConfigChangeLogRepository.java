package com.wisread.repository;

import com.wisread.entity.ConfigChangeLog;
import org.apache.ibatis.annotations.Mapper;

/**
 * 配置变更审计日志（config_change_logs）的数据访问接口。
 * 仅插入，无更新；敏感值已由服务层脱敏。
 */
@Mapper
public interface ConfigChangeLogRepository extends BaseRepository<ConfigChangeLog> {
}
