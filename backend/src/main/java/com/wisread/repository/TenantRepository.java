package com.wisread.repository;

import com.wisread.entity.Tenant;
import org.apache.ibatis.annotations.Mapper;

/**
 * SaaS 租户（Tenant）的数据访问接口。
 * 基于 MyBatis-Plus，继承自 {@link BaseRepository}。
 */
@Mapper
public interface TenantRepository extends BaseRepository<Tenant> {
}
